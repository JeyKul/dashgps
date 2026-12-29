package dev.jey.dashgps.gps

import android.content.Context
import android.net.Uri


data class GpsPoint(
    val t: Double, val valid: Boolean, val lat: Double, val lon: Double,
    val speedKmh: Double, val heading: Double,
)

class Track(val format: String, val points: List<GpsPoint>) {
    val hasFix get() = points.any { it.valid }
    val valid get() = points.filter { it.valid }

    /** Position at t seconds, interpolated between samples (like the desktop app). */
    fun at(t: Double): GpsPoint? {
        var a: GpsPoint? = null
        var b: GpsPoint? = null
        for (p in points) {
            if (!p.valid) continue
            if (p.t <= t) a = p else { b = p; break }
        }
        if (a == null) return b
        if (b == null || b.t - a.t > 5) return a
        val f = (t - a.t) / (b.t - a.t)
        val dh = ((b.heading - a.heading + 540) % 360) - 180
        return GpsPoint(
            t, true, a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f,
            a.speedKmh + (b.speedKmh - a.speedKmh) * f, (a.heading + dh * f + 360) % 360,
        )
    }

    companion object {
        val EMPTY = Track("", emptyList())

        fun unpack(d: DoubleArray?): Track {
            if (d == null || d.isEmpty()) return EMPTY
            val fmt = when (d[0].toInt()) { 1 -> "novatek-youqing"; 2 -> "novatek"; else -> "" }
            val pts = ArrayList<GpsPoint>((d.size - 1) / 6)
            var i = 1
            while (i + 5 < d.size) {
                pts += GpsPoint(d[i], d[i + 1] != 0.0, d[i + 2], d[i + 3], d[i + 4], d[i + 5])
                i += 6
            }
            return Track(fmt, pts)
        }

        /** Local file or content:// URI. The parser reads through /proc/self/fd. */
        fun parse(context: Context, uri: Uri): Track = try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                unpack(GpsNative.parseFile("/proc/self/fd/${pfd.fd}"))
            } ?: EMPTY
        } catch (e: Exception) {
            EMPTY
        }

        fun parseRemote(reader: RangeReader): Track =
            if (!reader.open()) EMPTY else unpack(GpsNative.parseRemote(reader))
    }
}

/** Random access for the native parser; implemented with HTTP ranges for the camera. */
interface RangeReader {
    fun open(): Boolean
    fun size(): Long
    fun read(offset: Long, buf: ByteArray, n: Int): Boolean
}

object GpsNative {
    init { System.loadLibrary("dashgps_jni") }
    external fun parseFile(path: String): DoubleArray?
    external fun parseRemote(reader: RangeReader): DoubleArray?
}

