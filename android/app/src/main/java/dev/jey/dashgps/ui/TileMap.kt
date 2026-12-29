package dev.jey.dashgps.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

data class LatLon(val lat: Double, val lon: Double)

/** OpenStreetMap tiles over the phone's normal internet, cached on disk. */
object Tiles {
    private var client: OkHttpClient? = null
    private val mem = object : LruCache<String, ImageBitmap>(160) {}
    private val inFlight = HashSet<String>()
    private val limit = Semaphore(4)

    fun client(ctx: Context): OkHttpClient = client ?: OkHttpClient.Builder()
        .cache(Cache(File(ctx.cacheDir, "tiles"), 100L shl 20))
        .build().also { client = it }

    fun cached(key: String): ImageBitmap? = mem.get(key)

    suspend fun load(ctx: Context, z: Int, x: Int, y: Int): ImageBitmap? {
        val key = "$z/$x/$y"
        mem.get(key)?.let { return it }
        synchronized(inFlight) { if (!inFlight.add(key)) return null }
        try {
            return limit.withPermit {
                withContext(Dispatchers.IO) {
                    runCatching {
                        client(ctx).newCall(
                            Request.Builder().url("https://tile.openstreetmap.org/$key.png")
                                // OSM tile policy: identify the app
                                .header("User-Agent", "DashGPS-Android/0.1 (+https://github.com/JeyKul/dashgps)")
                                .build(),
                        ).execute().use { r ->
                            if (!r.isSuccessful) return@runCatching null
                            val bytes = r.body!!.bytes()
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                        }
                    }.getOrNull()?.also { mem.put(key, it) }
                }
            }
        } finally {
            synchronized(inFlight) { inFlight.remove(key) }
        }
    }
}

private fun worldX(lon: Double) = (lon + 180.0) / 360.0
private fun worldY(lat: Double): Double {
    val r = Math.toRadians(lat.coerceIn(-85.0, 85.0))
    return (1 - ln(tan(r) + 1 / cos(r)) / PI) / 2
}

/**
 * Slippy map with the clip routes (current one highlighted) and the car.
 * [follow] keeps the car centered; panning by hand turns it off via [onFollowChange].
 */
@Composable
fun TileMap(
    tracks: List<List<LatLon>>,
    current: Int,
    car: LatLon?,
    heading: Double,
    follow: Boolean,
    onFollowChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    fitKey: Any? = null,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var zoom by remember { mutableStateOf(3.0) }
    var center by remember { mutableStateOf(Offset(0.5f, 0.5f)) } // normalized mercator
    var size by remember { mutableStateOf(IntSize.Zero) }
    var tileTick by remember { mutableIntStateOf(0) }
    val density = ctx.resources.displayMetrics.density
    val tileSize = 256f * density / 1.5f  // tiles a bit larger on high-dpi phones

    fun fit() {
        val pts = (tracks.getOrNull(current)?.takeIf { it.isNotEmpty() } ?: tracks.flatten())
        if (pts.isEmpty() || size.width == 0) return
        val xs = pts.map { worldX(it.lon) }
        val ys = pts.map { worldY(it.lat) }
        val w = max(xs.max() - xs.min(), 1e-7)
        val h = max(ys.max() - ys.min(), 1e-7)
        val z = min(ln(size.width * 0.8 / (w * tileSize)) / ln(2.0), ln(size.height * 0.8 / (h * tileSize)) / ln(2.0))
        zoom = floor(z).coerceIn(3.0, 18.0)
        center = Offset(((xs.max() + xs.min()) / 2).toFloat(), ((ys.max() + ys.min()) / 2).toFloat())
    }

    LaunchedEffect(fitKey, size, tracks.size) { if (!follow) fit() }
    LaunchedEffect(car, follow) {
        if (follow && car != null) {
            center = Offset(worldX(car.lon).toFloat(), worldY(car.lat).toFloat())
            if (zoom < 12) zoom = 16.0
        }
    }

    // clip: tiles beyond the edge must not paint over the player controls
    Box(modifier.clipToBounds().semantics { contentDescription = "Map with the route" }) {
        Canvas(
            Modifier.fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, gzoom, _ ->
                        val scale = tileSize * 2.0.pow(zoom)
                        if (pan != Offset.Zero) {
                            onFollowChange(false)
                            center = Offset((center.x - pan.x / scale).toFloat(), (center.y - pan.y / scale).toFloat())
                        }
                        zoom = (zoom + ln(gzoom.toDouble()) / ln(2.0)).coerceIn(2.0, 19.0)
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = { zoom = (zoom + 1).coerceAtMost(19.0) })
                },
        ) {
            size = IntSize(this.size.width.toInt(), this.size.height.toInt())
            @Suppress("UNUSED_EXPRESSION") tileTick
            val z = zoom.roundToInt().coerceIn(2, 19)
            val scale = tileSize * 2.0.pow(zoom)
            val tScale = (scale / 2.0.pow(z)).toFloat() // on-screen size of one tile
            fun toScreen(x: Double, y: Double) = Offset(
                ((x - center.x) * scale + this.size.width / 2).toFloat(),
                ((y - center.y) * scale + this.size.height / 2).toFloat(),
            )
            drawRect(Color(0xFFE5E3DF))
            val n = 1 shl z
            val left = center.x - this.size.width / 2 / scale
            val top = center.y - this.size.height / 2 / scale
            val x0 = floor(left * n).toInt()
            val y0 = floor(top * n).toInt()
            val x1 = floor((center.x + this.size.width / 2 / scale) * n).toInt()
            val y1 = floor((center.y + this.size.height / 2 / scale) * n).toInt()
            for (ty in max(0, y0)..min(n - 1, y1)) for (tx in x0..x1) {
                val wx = ((tx % n) + n) % n
                val img = Tiles.cached("$z/$wx/$ty")
                val o = toScreen(tx.toDouble() / n, ty.toDouble() / n)
                if (img != null) {
                    drawImage(img, dstOffset = IntOffset(o.x.roundToInt(), o.y.roundToInt()),
                        dstSize = IntSize(tScale.roundToInt() + 1, tScale.roundToInt() + 1))
                } else {
                    scope.launch { if (Tiles.load(ctx, z, wx, ty) != null) tileTick++ }
                }
            }
            tracks.forEachIndexed { i, line ->
                if (line.size < 2) return@forEachIndexed
                val p = Path()
                line.forEachIndexed { k, ll ->
                    val s = toScreen(worldX(ll.lon), worldY(ll.lat))
                    if (k == 0) p.moveTo(s.x, s.y) else p.lineTo(s.x, s.y)
                }
                val cur = i == current
                drawPath(p, if (cur) Color(0xFF1E88E5) else Color(0x991E88E5),
                    style = Stroke(width = (if (cur) 5f else 3f) * density, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            car?.let {
                val s = toScreen(worldX(it.lon), worldY(it.lat))
                rotate(heading.toFloat(), s) {
                    val a = Path().apply {
                        moveTo(s.x, s.y - 11 * density)
                        lineTo(s.x + 8 * density, s.y + 9 * density)
                        lineTo(s.x, s.y + 4 * density)
                        lineTo(s.x - 8 * density, s.y + 9 * density)
                        close()
                    }
                    drawPath(a, Color(0xFFE53935))
                    drawPath(a, Color.White, style = Stroke(1.5f * density))
                }
            }
        }
        Text(
            "© OpenStreetMap contributors",
            fontSize = 9.sp,
            color = Color.DarkGray,
            modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp),
            style = MaterialTheme.typography.labelSmall,
        )
        overlay()
    }
}
