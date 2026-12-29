package dev.jey.dashgps.cam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.PatternMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.net.InetSocketAddress
import kotlin.coroutines.coroutineContext

object CamNetwork {
    /** A Wi-Fi network on which a dashcam answers, or null. */
    suspend fun find(context: Context): Pair<Network, String>? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val live = withTimeoutOrNull(6000) { CamClient(n).probe() } ?: continue
            return n to live
        }
        return null
    }

    /**
     * Asks Android to join a RedTiger camera network (system dialog to pick it).
     * The connection belongs to this app and ends when the callback is released.
     */
    fun request(context: Context, prefix: String = "REDTIGER", pass: String = "12345678"): Flow<Network?> = callbackFlow {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val spec = WifiNetworkSpecifier.Builder()
            .setSsidPattern(PatternMatcher(prefix, PatternMatcher.PATTERN_PREFIX))
            .setWpa2Passphrase(pass)
            .build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(network) }
            override fun onUnavailable() { trySend(null) }
            override fun onLost(network: Network) { trySend(null) }
        }
        cm.requestNetwork(req, cb)
        awaitClose { cm.unregisterNetworkCallback(cb) }
    }
}

sealed interface CamEvent {
    data class Gps(val gps: LiveGps) : CamEvent
    data class Recording(val on: Boolean) : CamEvent
}

/** Port 3333: the camera keeps sending XML documents (live GPS, state changes). */
fun CamClient.events(): Flow<CamEvent> = flow {
    while (coroutineContext.isActive) {
        try {
            val sock = (network?.socketFactory ?: javax.net.SocketFactory.getDefault()).createSocket()
            sock.use { s ->
                s.connect(InetSocketAddress(host, CamClient.EVENT_PORT), 5000)
                s.soTimeout = 15000
                val input = s.getInputStream()
                val buf = ByteArray(4096)
                val acc = StringBuilder()
                while (coroutineContext.isActive) {
                    val n = input.read(buf)
                    if (n < 0) break
                    acc.append(String(buf, 0, n, Charsets.UTF_8))
                    while (true) {
                        val end = acc.indexOf("</Function>")
                        if (end < 0) break
                        val doc = acc.substring(0, end)
                        acc.delete(0, end + "</Function>".length)
                        val cmd = Regex("<Cmd>(\\d+)</Cmd>").find(doc)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                        val str = Regex("<String>([^<]*)</String>").find(doc)?.groupValues?.get(1)
                        val st = Regex("<Status>(-?\\d+)</Status>").find(doc)?.groupValues?.get(1)?.toIntOrNull()
                        when {
                            cmd == 8002 && str != null -> parseLiveGps(str)?.let { emit(CamEvent.Gps(it)) }
                            cmd == 3020 && (st == 1 || st == 2) -> emit(CamEvent.Recording(st == 1))
                        }
                    }
                    if (acc.length > 65536) acc.setLength(0)
                }
            }
        } catch (e: Exception) {
            // camera busy or out of range; try again
        }
        delay(2000)
    }
}.flowOn(Dispatchers.IO)

/** MJPEG live view (multipart/x-mixed-replace). Frames found by JPEG SOI/EOI markers. */
fun CamClient.liveFrames(url: String): Flow<Bitmap> = flow {
    while (coroutineContext.isActive) {
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val input = r.body!!.byteStream()
                val buf = ByteArray(32768)
                var data = ByteArray(0)
                var len = 0
                while (coroutineContext.isActive) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (len + n > data.size) data = data.copyOf(maxOf(data.size * 2, len + n))
                    System.arraycopy(buf, 0, data, len, n)
                    len += n
                    while (true) {
                        val soi = indexOf(data, len, 0xFF.toByte(), 0xD8.toByte(), 0)
                        if (soi < 0) { len = 0; break }
                        val eoi = indexOf(data, len, 0xFF.toByte(), 0xD9.toByte(), soi + 2)
                        if (eoi < 0) {
                            if (soi > 0) { System.arraycopy(data, soi, data, 0, len - soi); len -= soi }
                            break
                        }
                        BitmapFactory.decodeByteArray(data, soi, eoi + 2 - soi)?.let { emit(it) }
                        System.arraycopy(data, eoi + 2, data, 0, len - eoi - 2)
                        len -= eoi + 2
                    }
                    if (len > 8 shl 20) len = 0
                }
            }
        } catch (e: Exception) {
            // interrupted (mode change, out of range); reconnect
        }
        delay(1500)
    }
}.flowOn(Dispatchers.IO)

private fun indexOf(d: ByteArray, len: Int, a: Byte, b: Byte, from: Int): Int {
    var i = from
    while (i + 1 < len) {
        if (d[i] == a && d[i + 1] == b) return i
        i++
    }
    return -1
}
