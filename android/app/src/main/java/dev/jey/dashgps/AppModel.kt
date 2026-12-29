package dev.jey.dashgps

import android.app.Application
import android.content.ContentValues
import android.net.Network
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.jey.dashgps.cam.CamClient
import dev.jey.dashgps.cam.CamEvent
import dev.jey.dashgps.cam.CamMenuItem
import dev.jey.dashgps.cam.CamNetwork
import dev.jey.dashgps.cam.CamReply
import dev.jey.dashgps.cam.FirmwareInfo
import dev.jey.dashgps.cam.LiveGps
import dev.jey.dashgps.cam.events
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException

enum class Screen { Start, Camera, Player }

sealed interface Conn {
    data object Idle : Conn
    data object Searching : Conn
    data class Connected(val liveUrl: String) : Conn
    data object Lost : Conn
    data class Failed(val why: String) : Conn
}

/** Waiting screen of "Download & show map". */
data class Prep(val permille: Int, val text: String)

class AppModel(app: Application) : AndroidViewModel(app) {
    var screen by mutableStateOf(Screen.Start)
    var conn by mutableStateOf<Conn>(Conn.Idle)
    var cam by mutableStateOf<CamClient?>(null)
        private set
    var recording by mutableStateOf(false)
    var live by mutableStateOf<LiveGps?>(null)
    var message by mutableStateOf<String?>(null)

    var camClips by mutableStateOf<List<PlayClip>?>(null)
    var filesStatus by mutableStateOf("")
    var filesLoading by mutableStateOf(false)

    var playerClips by mutableStateOf<List<PlayClip>>(emptyList())
    var playerStart by mutableStateOf(0)
    var playerKey by mutableStateOf(0)       // new list -> new player
    var prep by mutableStateOf<Prep?>(null)
    var cameFromCamera by mutableStateOf(false)

    var menu by mutableStateOf<List<CamMenuItem>>(emptyList())
    var settingValues by mutableStateOf<Map<Int, Int>>(emptyMap())
    var deviceInfo by mutableStateOf<Map<String, String>>(emptyMap())
    var firmware by mutableStateOf<FirmwareInfo?>(null)

    private var session: Job? = null
    private var request: Job? = null
    private var download: Job? = null

    // ---- connection ----

    /** Looks for a camera on the Wi-Fi the phone is on. */
    fun connect() {
        if (conn is Conn.Connected || conn is Conn.Searching) return
        conn = Conn.Searching
        viewModelScope.launch {
            val found = CamNetwork.find(getApplication())
            if (found == null) conn = Conn.Failed("No dashcam found on the current Wi-Fi.")
            else start(found.first, found.second)
        }
    }

    /** Lets Android join the camera's network (system dialog), then connects. */
    fun quickConnect() {
        request?.cancel()
        conn = Conn.Searching
        request = viewModelScope.launch {
            CamNetwork.request(getApplication()).collect { n ->
                if (n == null) {
                    if (conn !is Conn.Connected) conn = Conn.Failed("The phone could not join the camera's Wi-Fi.")
                    else lost()
                    return@collect
                }
                val c = CamClient(n)
                val liveUrl = c.probe()
                if (liveUrl == null) conn = Conn.Failed("Joined the network, but no dashcam answers.")
                else start(n, liveUrl)
            }
        }
    }

    private fun start(n: Network, liveUrl: String) {
        session?.cancel()
        val c = CamClient(n)
        cam = c
        conn = Conn.Connected(liveUrl)
        session = viewModelScope.launch {
            launch {
                c.events().collect { e ->
                    when (e) {
                        is CamEvent.Gps -> live = e.gps
                        is CamEvent.Recording -> recording = e.on
                    }
                }
            }
            launch { recording = c.status()[2001] == 1 }
            var missed = 0
            while (isActive) {
                delay(3000)
                if (download?.isActive == true) continue  // the camera is busy sending
                missed = if (c.command(3016).ok) 0 else missed + 1
                if (missed >= 3) { lost(); break }
            }
        }
    }

    private fun lost() {
        session?.cancel()
        conn = Conn.Lost
        // comes back by itself when the camera is in range again
        viewModelScope.launch {
            while (conn == Conn.Lost) {
                val found = CamNetwork.find(getApplication())
                if (found != null) { start(found.first, found.second); break }
                delay(4000)
            }
        }
    }

    fun disconnect() {
        session?.cancel()
        request?.cancel()
        cam = null
        conn = Conn.Idle
        camClips = null
        live = null
    }

    private suspend fun cmd(block: suspend (CamClient) -> CamReply, ok: String? = null): Boolean {
        val c = cam ?: return false
        val r = block(c)
        message = if (r.ok) ok else r.error.ifEmpty { "The camera did not accept this." }
        return r.ok
    }

    // ---- live ----

    fun toggleRecording() = viewModelScope.launch {
        val on = !recording
        if (cmd({ it.setRecording(on) })) recording = on
    }

    fun takePhoto() = viewModelScope.launch { cmd({ it.command(2017) }, "Photo taken.") }

    fun switchLiveCamera() = viewModelScope.launch {
        val c = cam ?: return@launch
        val next = (c.status()[3028] ?: 0) % 3 + 1  // same cycling as the official app
        cmd({ it.command(3028, mapOf("par" to next.toString())) })
    }

    // ---- recordings ----

    fun loadFiles(force: Boolean = false) {
        val c = cam ?: return
        if (filesLoading || (camClips != null && !force)) return
        filesLoading = true
        filesStatus = "Reading the card… this takes about half a minute for a full card."
        viewModelScope.launch {
            try {
                val files = c.files { folder, n -> filesStatus = "Reading the card… $folder ($n files so far)" }
                camClips = pairCamFiles(files, c::url)
                filesStatus = ""
            } catch (e: IOException) {
                filesStatus = "Could not read the file list from the camera."
            } finally {
                filesLoading = false
            }
        }
    }

    fun openPlayer(clips: List<PlayClip>, start: Int, fromCamera: Boolean) {
        playerClips = clips
        playerStart = start
        playerKey++
        cameFromCamera = fromCamera
        prep = null
        screen = Screen.Player
    }

    /** Streams: the whole card, so previous / next work. */
    fun play(clip: PlayClip) {
        val all = camClips ?: return
        openPlayer(all, all.indexOf(clip).coerceAtLeast(0), true)
    }

    /** Like the official app: copy to the phone first, then play with the map. */
    fun downloadAndShow(clips: List<PlayClip>) = startDownload(clips, show = true)

    fun downloadOnly(clips: List<PlayClip>) = startDownload(clips, show = false)

    private fun startDownload(clips: List<PlayClip>, show: Boolean) {
        val c = cam ?: return
        if (download?.isActive == true) return
        if (show) {
            prep = Prep(0, "starting…")
            cameFromCamera = true
            screen = Screen.Player
        }
        download = viewModelScope.launch {
            val files = clips.flatMap { listOfNotNull(it.camPath?.let { p -> p to it.size }, it.rearPath?.let { p -> p to it.rearSize }) }
            val total = files.sumOf { it.second }.coerceAtLeast(1)
            var done = 0L
            val saved = HashMap<String, Uri>()
            try {
                for ((path, _) in files) {
                    saved[path] = saveToMovies(c, path) { got ->
                        val now = done + got
                        val text = "${mb(now)} of ${mb(total)}"
                        if (show) prep = Prep((1000 * now / total).toInt(), text)
                        else message = "Downloading… $text"
                    }.also { done += sizeOf(it) }
                }
                message = "Saved ${files.size} file(s) in Movies/DashGPS."
                if (show) {
                    val local = clips.map { cl ->
                        PlayClip(saved[cl.camPath]!!, cl.rearPath?.let { saved[it] }, cl.start, cl.name, size = cl.size)
                    }
                    openPlayer(local, 0, true)
                }
            } catch (e: Exception) {
                message = "Download failed: ${e.message}"
                if (show) { prep = null; screen = Screen.Camera }
            }
        }
    }

    fun cancelDownload() {
        download?.cancel()
        prep = null
        screen = Screen.Camera
    }

    private fun sizeOf(uri: Uri): Long = getApplication<Application>().contentResolver
        .openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0

    private suspend fun saveToMovies(c: CamClient, path: String, progress: (Long) -> Unit): Uri = withContext(Dispatchers.IO) {
        val name = path.substringAfterLast('/')
        val resolver = getApplication<Application>().contentResolver
        val coll = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        // already downloaded?
        resolver.query(coll, arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.SIZE),
            "${MediaStore.Video.Media.DISPLAY_NAME}=? AND ${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?",
            arrayOf(name, "Movies/DashGPS%"), null)?.use { cur ->
            if (cur.moveToFirst() && cur.getLong(1) > 0) return@withContext android.content.ContentUris.withAppendedId(coll, cur.getLong(0))
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DashGPS")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(coll, values) ?: throw IOException("cannot create file")
        try {
            c.http.newCall(Request.Builder().url(c.url(path)).build()).execute().use { r ->
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                resolver.openOutputStream(uri)!!.use { out ->
                    val input = r.body!!.byteStream()
                    val buf = ByteArray(256 * 1024)
                    var got = 0L
                    var last = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (got - last > 2 shl 20) { last = got; withContext(Dispatchers.Main) { progress(got) } }
                    }
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    fun delete(clips: List<PlayClip>) = viewModelScope.launch {
        val c = cam ?: return@launch
        var failed = 0
        val paths = clips.flatMap { listOfNotNull(it.camPath, it.rearPath) }
        for (p in paths) if (!c.command(4003, mapOf("str" to c.cardPath(p))).ok) failed++
        message = if (failed == 0) "Deleted ${paths.size} file(s)."
                  else "The camera refused to delete $failed file(s). It may need to stop recording first."
        loadFiles(force = true)
    }

    // ---- settings / device ----

    fun loadSettings() = viewModelScope.launch {
        val c = cam ?: return@launch
        menu = c.menu()
        settingValues = c.status()
    }

    fun setSetting(cmd: Int, value: Int) = viewModelScope.launch {
        val c = cam ?: return@launch
        val r = c.setSetting(cmd, value)
        message = if (r.ok) "Setting saved." else r.error
        settingValues = c.status()
    }

    fun syncClock() = viewModelScope.launch { cmd({ it.syncTime() }, "The camera clock is now set to the phone's time.") }

    fun loadDevice() = viewModelScope.launch {
        val c = cam ?: return@launch
        val info = LinkedHashMap<String, String>()
        info["Firmware"] = c.command(3012).string
        val card = c.command(3024)
        info["SD card"] = if (card.value == "1") "Inserted" else "No card / card error"
        val free = c.command(3017)
        val total = Regex("<Value2>(\\d+)</Value2>").find(free.xml)?.groupValues?.get(1)?.toLongOrNull()
        info["Free space"] = free.value.toLongOrNull()?.let { f -> if (total != null) "${gb(f)} of ${gb(total)}" else gb(f) } ?: "–"
        info["Wi-Fi name"] = Regex("<SSID>([^<]*)</SSID>").find(c.command(3029).xml)?.groupValues?.get(1) ?: "–"
        deviceInfo = info
        firmware = c.firmwareInfo()
    }

    fun changeWifi(name: String, pass: String) = viewModelScope.launch {
        val c = cam ?: return@launch
        if (!cmd({ it.command(3003, mapOf("str" to name)) })) return@launch
        if (pass.isNotEmpty() && !cmd({ it.command(3004, mapOf("str" to pass)) })) return@launch
        c.command(3018)
        message = "Wi-Fi changed. Connect the phone to the new network."
    }

    fun formatCard() = viewModelScope.launch {
        if (cmd({ it.command(3010, mapOf("par" to "1")) }, "The card was formatted.")) camClips = null
    }

    fun factoryReset() = viewModelScope.launch {
        cmd({ it.command(3011) }, "The camera was reset. It may restart its Wi-Fi with the default name and password.")
    }

    // ---- firmware ----

    var fwStatus by mutableStateOf("")
    var fwProgress by mutableStateOf<Float?>(null)
    var fwOffer by mutableStateOf<dev.jey.dashgps.cam.FirmwareOffer?>(null)

    fun checkFirmware() = viewModelScope.launch {
        val c = cam ?: return@launch
        fwStatus = "Asking the camera for its model and firmware…"
        val info = c.firmwareInfo() ?: run { fwStatus = "This camera does not support firmware updates over Wi-Fi."; return@launch }
        firmware = info
        fwStatus = "Checking RedTiger's update server…"
        val offer = c.checkFirmwareOnline(info)
        fwOffer = offer
        fwStatus = when {
            offer.error.isNotEmpty() -> offer.error
            offer.status != 1 || offer.url.isEmpty() -> "No update available for your ${info.model}. Installed: ${info.firmware}"
            else -> "Update available: ${offer.version.ifEmpty { "new version" }}"
        }
    }

    fun installOnlineUpdate() = viewModelScope.launch {
        val offer = fwOffer ?: return@launch
        val c = cam ?: return@launch
        fwStatus = "Downloading firmware…"
        fwProgress = 0f
        val file = java.io.File(getApplication<Application>().cacheDir, "firmware.bin")
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                c.internet.newCall(Request.Builder().url(offer.url).build()).execute().use { r ->
                    if (!r.isSuccessful) return@runCatching false
                    file.outputStream().use { r.body!!.byteStream().copyTo(it) }
                }
                val md5 = java.security.MessageDigest.getInstance("MD5").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
                (offer.md5.isEmpty() || md5 == offer.md5) && (offer.size == 0L || file.length() == offer.size)
            }.getOrDefault(false)
        }
        if (!ok) {
            fwProgress = null
            fwStatus = "The download failed or is damaged (checksum does not match). Nothing was installed."
            return@launch
        }
        installFile(file)
    }

    fun installFromUri(uri: Uri, name: String) = viewModelScope.launch {
        val file = java.io.File(getApplication<Application>().cacheDir, "firmware.bin")
        withContext(Dispatchers.IO) {
            getApplication<Application>().contentResolver.openInputStream(uri)!!.use { i -> file.outputStream().use { i.copyTo(it) } }
        }
        installFile(file)
    }

    private suspend fun installFile(file: java.io.File) {
        val c = cam ?: return
        val info = firmware ?: c.firmwareInfo() ?: run { fwStatus = "This camera does not support firmware updates over Wi-Fi."; return }
        if (file.length() < 512 * 1024 || file.length() > 256L shl 20) {
            fwStatus = "This does not look like a camera firmware file."
            fwProgress = null
            return
        }
        fwStatus = "Copying firmware to the camera… keep it powered."
        fwProgress = 0f
        c.setRecording(false)
        val ok = c.uploadFirmware(info, file) { p -> viewModelScope.launch { fwProgress = p } }
        if (!ok) {
            fwProgress = null
            fwStatus = "Copying the firmware to the camera failed. Nothing was installed."
            c.setRecording(true)
            return
        }
        val r = c.startFirmwareUpdate()
        fwProgress = null
        fwStatus = if (r.ok) "The camera is updating now and restarts by itself. Keep it powered, then connect again."
                   else r.error
    }

    /** Pre-filled GitHub issue so owners of other cameras can help add support. */
    fun issueUrl(): String {
        val fw = firmware
        val body = buildString {
            appendLine("**Camera brand and model:** ")
            appendLine()
            appendLine("**What works / what does not:** ")
            appendLine()
            appendLine("---")
            appendLine("Detected by DashGPS for Android ${BuildConfig.VERSION_NAME}:")
            if (fw != null) {
                appendLine("- model: ${fw.model}")
                appendLine("- firmware: ${fw.firmware}")
                appendLine("- OTA version: ${fw.otaVersion}")
            }
            appendLine("- Wi-Fi: ${if (conn is Conn.Connected) "camera answered (Novatek protocol)" else "no camera found"}")
        }
        val title = "Camera support: " + (fw?.model ?: "")
        return "https://github.com/JeyKul/dashgps/issues/new?title=" + Uri.encode(title) + "&body=" + Uri.encode(body)
    }

    companion object {
        fun mb(b: Long) = "%.1f MB".format(b / 1048576.0)
        fun gb(b: Long) = "%.1f GB".format(b / 1073741824.0)
    }
}
