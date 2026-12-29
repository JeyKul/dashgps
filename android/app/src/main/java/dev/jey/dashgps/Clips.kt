package dev.jey.dashgps

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dev.jey.dashgps.cam.CamFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** One recording: front video and optional rear video with the same start time. */
data class PlayClip(
    val front: Uri,
    val rear: Uri?,
    val start: Date?,
    val name: String,
    val camPath: String? = null,   // set when streamed from the camera
    val size: Long = 0,
    val rearPath: String? = null,
    val rearSize: Long = 0,
    val locked: Boolean = false,
) {
    val remote get() = camPath != null
}

private val VIDEO_EXT = setOf("mp4", "mov", "ts")

/** "20260101120000_000001F.MP4" -> start time; also 2026_1031_163028 style names. */
fun timeFromName(name: String): Date? {
    val digits = StringBuilder()
    for (c in name) {
        if (c.isDigit()) digits.append(c)
        else if (c != '_' && c != '-') {
            if (digits.length >= 14) break
            if (digits.isNotEmpty() && digits.length < 8) digits.clear()
        }
        if (digits.length == 14) break
    }
    if (digits.length < 14) return null
    return runCatching { SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { isLenient = false }.parse(digits.substring(0, 14)) }.getOrNull()
}

private fun isRear(name: String, dir: String): Boolean? {
    val base = name.substringBeforeLast('.')
    if (base.endsWith("R", true) || base.endsWith("_B", true)) return true
    if (base.endsWith("F", true) || base.endsWith("_A", true)) return false
    val d = dir.lowercase()
    if (d.endsWith("_r") || d.contains("rear") || d.contains("back")) return true
    if (d.endsWith("_f") || d.contains("front")) return false
    return null
}

private data class Found(val uri: Uri, val name: String, val dir: String, val size: Long, val modified: Long)

/** Finds all videos below a folder picked with the system picker (SD card, USB, phone). */
fun scanTree(ctx: Context, tree: Uri, progress: (Int) -> Unit = {}): List<PlayClip> {
    val found = ArrayList<Found>()
    fun walk(docId: String, dirName: String, depth: Int) {
        if (depth > 6) return
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        ctx.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val name = c.getString(1) ?: continue
                if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (!name.startsWith(".") && !name.equals("System Volume Information", true)) walk(id, name, depth + 1)
                } else if (name.substringAfterLast('.', "").lowercase() in VIDEO_EXT) {
                    found += Found(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, dirName, c.getLong(3), c.getLong(4))
                    if (found.size % 50 == 0) progress(found.size)
                }
            }
        }
    }
    walk(DocumentsContract.getTreeDocumentId(tree), "", 0)
    return pair(found)
}

fun pairUris(ctx: Context, uris: List<Uri>): List<PlayClip> {
    val found = uris.map { u ->
        var name = u.lastPathSegment?.substringAfterLast('/') ?: "video.mp4"
        var size = 0L
        ctx.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst()) { c.getString(0)?.let { name = it }; size = c.getLong(1) } }
        Found(u, name, "", size, 0)
    }
    return pair(found)
}

private fun pair(found: List<Found>): List<PlayClip> {
    var fronts = found.filter { isRear(it.name, it.dir) != true }
    var rears = found.filter { isRear(it.name, it.dir) == true }
    if (fronts.isEmpty()) { fronts = rears; rears = emptyList() }
    fun t(f: Found) = timeFromName(f.name) ?: Date(f.modified)
    val fs = fronts.sortedWith(compareBy({ t(it) }, { it.name }))
    val rs = rears.sortedWith(compareBy({ t(it) }, { it.name }))
    val out = ArrayList<PlayClip>()
    var r = 0
    for (f in fs) {
        val start = t(f)
        var rear: Found? = null
        while (r < rs.size && (start.time - t(rs[r]).time) / 1000 > 5) r++
        if (r < rs.size && abs(t(rs[r]).time - start.time) / 1000 <= 5) rear = rs[r++]
        out += PlayClip(f.uri, rear?.uri, start, f.name, size = f.size, rearSize = rear?.size ?: 0)
    }
    return out
}

/** Pairs the camera's files by the start time in the name (front and rear share it). */
fun pairCamFiles(files: List<CamFile>, url: (String) -> String): List<PlayClip> {
    val groups = LinkedHashMap<String, MutableList<CamFile>>()
    for (f in files) {
        if (f.name.substringAfterLast('.', "").lowercase() !in VIDEO_EXT) continue
        groups.getOrPut(f.name.substringBefore('_') + if (f.locked) "L" else "") { ArrayList() } += f
    }
    return groups.values.mapNotNull { g ->
        val front = g.firstOrNull { !it.rear }
        val rear = g.firstOrNull { it.rear }
        val main = front ?: rear ?: return@mapNotNull null
        PlayClip(
            Uri.parse(url(main.path)), if (front != null && rear != null) Uri.parse(url(rear.path)) else null,
            timeFromName(main.name) ?: main.time, main.name, camPath = main.path, size = main.size,
            rearPath = if (front != null) rear?.path else null, rearSize = if (front != null) rear?.size ?: 0 else 0,
            locked = g.any { it.locked },
        )
    }.sortedBy { it.start }
}
