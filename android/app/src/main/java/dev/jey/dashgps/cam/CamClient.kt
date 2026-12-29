package dev.jey.dashgps.cam

import android.net.Network
import dev.jey.dashgps.gps.RangeReader
import dev.jey.dashgps.gps.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Answer of one command: <Function><Status/><Value/><String/></Function> or a <LIST> document. */
data class CamReply(val ok: Boolean, val status: Int, val value: String, val string: String, val xml: String, val error: String = "")

data class CamFile(
    val name: String, val path: String, val size: Long, val time: Date?,
    val rear: Boolean, val locked: Boolean,
)

data class CamMenuItem(val cmd: Int, val name: String, val options: List<Pair<Int, String>>)

data class LiveGps(
    val fix: Boolean, val lat: Double, val lon: Double, val speedKmh: Double, val course: Double,
    val altitude: Double, val satellites: Int, val gx: Double, val gy: Double, val gz: Double,
)

data class FirmwareInfo(
    val model: String, val sp: String, val deviceId: String, val firmware: String, val otaVersion: String,
    val targetDir: String, val targetName: String,
)

data class FirmwareOffer(
    val status: Int = -1, val url: String = "", val md5: String = "", val desc: String = "",
    val version: String = "", val size: Long = 0, val error: String = "",
)

/**
 * Talks to a Novatek dashcam over its Wi-Fi access point (see docs/WIFI.md).
 * All camera traffic goes through [network] so it works while mobile data stays
 * the phone's default (map tiles, update server).
 */
class CamClient(val network: Network?, val host: String = DEFAULT_HOST) {
    companion object {
        const val DEFAULT_HOST = "192.168.1.254"
        const val EVENT_PORT = 3333
    }

    val http: OkHttpClient = OkHttpClient.Builder().apply {
        network?.let { socketFactory(it.socketFactory) }
        connectTimeout(5, TimeUnit.SECONDS)
        readTimeout(15, TimeUnit.SECONDS)
        retryOnConnectionFailure(true)
    }.build()

    /** Plain internet client for the vendor update server and map tiles. */
    val internet: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    // The camera's web server copes with one request at a time.
    private val lock = Mutex()

    fun url(path: String) = "http://$host$path"

    suspend fun command(cmd: Int, args: Map<String, String> = emptyMap()): CamReply {
        val q = buildString {
            append("/?custom=1&cmd=").append(cmd)
            for ((k, v) in args) append('&').append(k).append('=').append(java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20"))
        }
        return try {
            parseFunction(get(q))
        } catch (e: IOException) {
            CamReply(false, -1, "", "", "", "No answer from the camera (${e.message})")
        }
    }

    /** GET a path on the camera's web server, serialized with the commands. */
    suspend fun get(path: String): String = lock.withLock {
        withContext(Dispatchers.IO) {
            var last: IOException? = null
            repeat(3) { attempt ->
                try {
                    return@withContext readBody(path)
                } catch (e: IOException) {
                    last = e  // it sometimes drops a connection while busy; try again
                    Thread.sleep(150L * (attempt + 1))
                }
            }
            throw last ?: IOException("failed")
        }
    }

    // Some answers (the file list) come without Content-Length and the camera keeps
    // the connection open afterwards, so the closing tag ends the reply.
    private fun readBody(path: String): String {
        http.newCall(Request.Builder().url(url(path)).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val src = r.body!!.source()
            val out = StringBuilder()
            val buf = ByteArray(16384)
            val stream = src.inputStream()
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                out.append(String(buf, 0, n, Charsets.UTF_8))
                val tail = out.takeLast(32).trim()
                if (tail.endsWith("</LIST>") || tail.endsWith("</Function>") || tail.endsWith("</html>", true)) break
            }
            return out.toString()
        }
    }

    private fun tag(xml: String, name: String): String? {
        val m = Regex("<$name>([^<]*)</$name>", RegexOption.IGNORE_CASE).find(xml) ?: return null
        return m.groupValues[1]
    }

    private fun parseFunction(xml: String): CamReply {
        val st = tag(xml, "Status")?.trim()?.toIntOrNull() ?: 0
        val ok = st >= 0
        return CamReply(
            ok, st, tag(xml, "Value") ?: "", tag(xml, "String") ?: "", xml,
            if (ok) "" else if (st == -256) "The camera does not support this." else "The camera refused (code $st).",
        )
    }

    /** True if this is a Novatek dashcam. Also returns the MJPEG live view URL. */
    suspend fun probe(): String? {
        val r = command(2019)
        if (!r.ok || !r.xml.contains("LiveViewLink")) return null
        return tag(r.xml, "MovieLiveViewLink")?.trim() ?: "http://$host:8192"
    }

    // The XML list (3015) of a full card takes minutes, the folder listing seconds.
    suspend fun files(progress: (String, Int) -> Unit = { _, _ -> }): List<CamFile> {
        val root = get("/CARDV/")
        val dirs = Regex("""<a href="(/CARDV/[^"?]+)"><b>[^<]*</b></a><td align=center><i>folder""")
            .findAll(root).map { it.groupValues[1] }.toList()
        val all = ArrayList<CamFile>()
        for (d in dirs) {
            progress(d.substringAfterLast('/'), all.size)
            all += parseListing(get("$d/"), d)
        }
        return all.sortedBy { it.name }
    }

    private fun parseListing(html: String, dir: String): List<CamFile> {
        val row = Regex("""<a href="([^"?]+)"><b>([^<]+)</b></a><td align=right>\s*([0-9.]+)\s*([KMG]?B)<td align=right>([0-9/: ]+)""")
        val rearDir = dir.endsWith("_R", true)
        val up = dir.uppercase()
        val lockedDir = up.contains("EMR") || up.contains("LOCK") || up.endsWith("/RO")
        val fmt = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)
        return row.findAll(html).map { m ->
            val (path, name, v, u, t) = m.destructured
            val mult = when (u) { "GB" -> 1L shl 30; "MB" -> 1L shl 20; "KB" -> 1L shl 10; else -> 1L }
            val base = name.substringBeforeLast('.')
            CamFile(name, path, (v.toDouble() * mult).toLong(), runCatching { fmt.parse(t.trim()) }.getOrNull(),
                rearDir || base.endsWith("R"), lockedDir)
        }.toList()
    }

    suspend fun menu(): List<CamMenuItem> {
        val r = command(3031, mapOf("str" to "all"))
        if (!r.ok) return emptyList()
        return Regex("<Item>(.*?)</Item>", RegexOption.DOT_MATCHES_ALL).findAll(r.xml).mapNotNull { m ->
            val body = m.groupValues[1]
            val cmd = tag(body, "Cmd")?.toIntOrNull() ?: return@mapNotNull null
            val opts = Regex("<Option>.*?<Index>(\\d+)</Index>.*?<Id>([^<]*)</Id>.*?</Option>", RegexOption.DOT_MATCHES_ALL)
                .findAll(body).map { it.groupValues[1].toInt() to it.groupValues[2] }.toList()
            CamMenuItem(cmd, tag(body, "Name") ?: "", opts)
        }.toList()
    }

    suspend fun status(): Map<Int, Int> {
        val r = command(3014)
        if (!r.ok) return emptyMap()
        return Regex("<Cmd>(\\d+)</Cmd>\\s*<Status>(-?\\d+)</Status>").findAll(r.xml)
            .associate { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
    }

    suspend fun setRecording(on: Boolean) = command(2001, mapOf("par" to if (on) "1" else "0"))

    /** Like the official app: stop recording if needed, set, save, start again. */
    suspend fun setSetting(cmd: Int, value: Int): CamReply {
        val wasRecording = status()[2001] == 1
        if (wasRecording) setRecording(false)
        val r = command(cmd, mapOf("par" to value.toString()))
        if (r.ok) command(3021)
        if (wasRecording) setRecording(true)
        return r
    }

    suspend fun syncTime(): CamReply {
        val now = Date()
        val d = command(3005, mapOf("str" to SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)))
        if (!d.ok) return d
        return command(3006, mapOf("str" to SimpleDateFormat("HH:mm:ss", Locale.US).format(now)))
    }

    /** The camera's own path form for commands: A:\CARDV\Movie_F\X.MP4 */
    fun cardPath(path: String) = "A:" + path.replace('/', '\\')

    // ---- GPS of a clip on the camera, via HTTP ranges ----

    fun rangeReader(path: String): RangeReader = object : RangeReader {
        private val block = 4096L
        private val cache = HashMap<Long, ByteArray>()
        private var size = 0L
        private var failures = 0

        override fun open(): Boolean { size = block; return fetch(0) != null && size > 0 }
        override fun size() = size

        override fun read(offset: Long, buf: ByteArray, n: Int): Boolean {
            var off = offset
            var done = 0
            while (done < n) {
                val blk = off / block
                val b = fetch(blk) ?: return false
                val inBlk = (off - blk * block).toInt()
                if (inBlk >= b.size) return false
                val take = minOf(n - done, b.size - inBlk)
                System.arraycopy(b, inBlk, buf, done, take)
                done += take
                off += take
            }
            return true
        }

        private fun fetch(blk: Long): ByteArray? {
            cache[blk]?.let { return it }
            if (failures > 8) return null
            val from = blk * block
            val to = minOf(size, from + block) - 1
            return try {
                http.newCall(Request.Builder().url(url(path)).header("Range", "bytes=$from-$to").build()).execute().use { r ->
                    if (r.code != 206) throw IOException("no range support")
                    r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()?.let { size = it }
                    val data = r.body!!.bytes()
                    if (cache.size > 256) cache.clear()
                    cache[blk] = data
                    data
                }
            } catch (e: IOException) {
                failures++
                Thread.sleep(100)
                if (failures <= 8) fetch(blk) else null
            }
        }
    }

    suspend fun track(path: String): Track = withContext(Dispatchers.IO) { Track.parseRemote(rangeReader(path)) }

    // ---- firmware ----

    suspend fun firmwareInfo(): FirmwareInfo? {
        val parts = command(9090).string.split('@')
        val id = command(9091).string
        val ota = command(9096).string
        val fw = command(3012).string
        val target = command(3026)
        val p = runCatching { java.net.URI(target.string.trim()).path }.getOrNull() ?: target.string.trim()
        if (!target.ok || !p.endsWith(".bin", true) || parts[0].isEmpty()) return null
        return FirmwareInfo(parts[0], parts.getOrElse(2) { "" }, id, fw, ota,
            p.substringBeforeLast('/') + "/", p.substringAfterLast('/'))
    }

    private fun vendor(path: String, body: JSONObject, token: String? = null): JSONObject {
        val b = Request.Builder().url("https://apigw.redtigercam.com/$path")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("Country", Locale.getDefault().country)
            .header("Language", Locale.getDefault().toLanguageTag())
            .header("System-Type", "android")
            // fixed value built into the official app, identifies the app, not a user
            .header("X-Basic-Auth", "Basic dGFubGlua19hcHA6QjhBOERCMzBDRUJBNEJCMEIzRkNCMzNDM0VDOTgxMTU=")
            .header("X-App-Brand", "redtiger")
            .header("X-App-Version", "1.19.0")
        token?.let { b.header("Authorization", it) }
        internet.newCall(b.build()).execute().use { r -> return JSONObject(r.body!!.string()) }
    }

    /** Same check as the official app: anonymous guest token, then checkOtaV2. */
    suspend fun checkFirmwareOnline(info: FirmwareInfo): FirmwareOffer = withContext(Dispatchers.IO) {
        try {
            val token = vendor("user/oauth2/getToken", JSONObject().put("phoneId", UUID.randomUUID().toString().replace("-", "")))
                .optJSONObject("data")?.optString("accessToken").orEmpty()
            if (token.isEmpty()) return@withContext FirmwareOffer(error = "The update server did not answer as expected.")
            val dev = JSONObject().put("deviceId", info.deviceId).put("model", info.model).put("otaVersion", info.otaVersion)
                .put("firmwareVersion", info.firmware).put("sp", info.sp)
            val item = vendor("api/checkOtaV2", JSONObject().put("data", JSONArray().put(dev)), token)
                .optJSONObject("data")?.optJSONArray("list")?.optJSONObject(0)
                ?: return@withContext FirmwareOffer(error = "The update server did not answer as expected.")
            FirmwareOffer(
                item.optInt("status", -1), item.optString("url").takeUnless { it == "null" }.orEmpty(),
                item.optString("md5").takeUnless { it == "null" }.orEmpty().lowercase(),
                item.optString("desc").takeUnless { it == "null" }.orEmpty(),
                item.optString("otaversion").takeUnless { it == "null" }.orEmpty(), item.optLong("size", 0),
            )
        } catch (e: Exception) {
            FirmwareOffer(error = "No connection to the update server (${e.message}).")
        }
    }

    /** Same request as the official app: multipart field "file", the name the camera expects. */
    suspend fun uploadFirmware(info: FirmwareInfo, file: File, progress: (Float) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = file.length()
            override fun writeTo(sink: BufferedSink) {
                file.inputStream().use { input ->
                    val buf = ByteArray(65536)
                    var sent = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        sent += n
                        progress(sent.toFloat() / file.length())
                    }
                }
            }
        }
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", info.targetName, body).build()
        val dir = info.targetDir.trimEnd('/')
        val slow = http.newBuilder().writeTimeout(120, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
        try {
            slow.newCall(Request.Builder().url(url(dir)).post(multipart).header("Connection", "close").build())
                .execute().use { it.isSuccessful }
        } catch (e: IOException) {
            false
        }
    }

    suspend fun startFirmwareUpdate() = command(3013)
}

/** Parses one 8002 event string, see docs/WIFI.md. */
fun parseLiveGps(s: String): LiveGps? {
    val f = s.split(' ').filter { it.isNotEmpty() }
    if (f.size < 12) return null
    fun coord(v: String, neg: Char): Double? {
        val c = v.indexOf(':')
        if (c < 1) return null
        val d = v.substring(c + 1).toDoubleOrNull() ?: return null
        return if (v[0].uppercaseChar() == neg) -d else d
    }
    val lat = coord(f[2], 'S')
    val lon = coord(f[3], 'W')
    val v = f[4].toDoubleOrNull() ?: 0.0
    val speed = when (f[5].lowercase()) { "mph" -> v * 1.609344; "nm/h" -> v * 1.852; else -> v }
    fun axis(x: String) = x.substringAfter(':').toDoubleOrNull() ?: 0.0
    return LiveGps(
        lat != null && lon != null && (lat != 0.0 || lon != 0.0), lat ?: 0.0, lon ?: 0.0, speed,
        f[6].toDoubleOrNull() ?: 0.0, f[7].toDoubleOrNull() ?: 0.0, f[8].toIntOrNull() ?: 0,
        axis(f[9]), axis(f[10]), axis(f[11]),
    )
}
