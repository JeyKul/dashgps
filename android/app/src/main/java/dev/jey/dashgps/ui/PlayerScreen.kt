package dev.jey.dashgps.ui

import android.content.res.Configuration
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.jey.dashgps.AppModel
import dev.jey.dashgps.PlayClip
import dev.jey.dashgps.gps.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
fun PlayerScreen(model: AppModel) {
    val p = model.prep
    if (p != null) {
        Preparing(model, p.permille, p.text)
        return
    }
    if (model.playerClips.isEmpty()) return
    androidx.compose.runtime.key(model.playerKey) { Player(model) }
}

@Composable
private fun Preparing(model: AppModel, permille: Int, text: String) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Text("Please wait, preparing video and map…", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text("Copying the recording from the camera: $text", textAlign = TextAlign.Center)
        LinearProgressIndicator(progress = { permille / 1000f }, modifier = Modifier.fillMaxWidth())
        TextButton(onClick = { model.cancelDownload() }) { Text("Cancel") }
    }
}

private enum class View { Front, Rear, Both }

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Player(model: AppModel) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clips = model.playerClips
    val cam = model.cam

    // camera URLs go over the camera's Wi-Fi, everything else (content://) locally
    fun newPlayer() = ExoPlayer.Builder(ctx).apply {
        if (cam != null) setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx, OkHttpDataSource.Factory(cam.http))))
    }.build()
    val front = remember { newPlayer() }
    val rear = remember { newPlayer().apply { volume = 0f } }
    DisposableEffect(Unit) { onDispose { front.release(); rear.release() } }
    val view = LocalView.current
    DisposableEffect(Unit) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }

    var index by remember { mutableIntStateOf(model.playerStart.coerceIn(0, clips.size - 1)) }
    var playing by remember { mutableStateOf(true) }
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    var seeking by remember { mutableStateOf<Float?>(null) }
    var camView by remember { mutableStateOf(View.Both) }
    var follow by remember { mutableStateOf(true) }
    var showList by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val tracks = remember { mutableStateMapOf<Int, Track>() }
    val loading = remember { HashSet<Int>() }
    val clip = clips[index]

    fun loadTrack(i: Int) {
        if (i !in clips.indices || tracks.containsKey(i) || !loading.add(i)) return
        val c = clips[i]
        scope.launch {
            val t = withContext(Dispatchers.IO) {
                // remote: only the index and GPS chunks are read (HTTP ranges), not the video
                if (c.camPath != null && cam != null) Track.parseRemote(cam.rangeReader(c.camPath)) else Track.parse(ctx, c.front)
            }
            tracks[i] = t
        }
    }

    LaunchedEffect(index) {
        front.setMediaItem(MediaItem.fromUri(clip.front))
        front.prepare()
        if (clip.rear != null) { rear.setMediaItem(MediaItem.fromUri(clip.rear)); rear.prepare() } else rear.clearMediaItems()
        front.playWhenReady = playing
        rear.playWhenReady = playing && clip.rear != null
        status = if (clip.remote) "Streaming from the camera · the route loads in a moment" else ""
        loadTrack(index)
        if (clip.remote) loadTrack(index + 1)  // ready when this one ends
        else { loadTrack(index + 1); loadTrack(index - 1) }
    }
    LaunchedEffect(tracks[index]) {
        val t = tracks[index] ?: return@LaunchedEffect
        status = when {
            t.format.isEmpty() -> "This clip has no GPS data"
            !t.hasFix -> "The camera had no GPS signal in this clip"
            clip.remote -> "Streaming from the camera"
            else -> ""
        }
    }
    DisposableEffect(front) {
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && index + 1 < clips.size) index++
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (clips[index].rear != null) { if (isPlaying) rear.play() else rear.pause() }
            }
        }
        front.addListener(l)
        onDispose { front.removeListener(l) }
    }
    LaunchedEffect(Unit) {
        while (true) {
            pos = front.currentPosition
            dur = front.duration.coerceAtLeast(0)
            // keep the rear camera in step
            if (clips[index].rear != null && kotlin.math.abs(rear.currentPosition - pos) > 400) rear.seekTo(pos)
            delay(200)
        }
    }

    fun seekTo(ms: Long) { front.seekTo(ms); if (clip.rear != null) rear.seekTo(ms) }
    fun toggle() { playing = !playing; front.playWhenReady = playing; rear.playWhenReady = playing && clip.rear != null }

    val day = clip.start?.let { d -> DateFormat.getDateInstance(DateFormat.LONG).format(d) }
    val dayClips = clips.indices.filter { i -> clips[i].start?.let { DateFormat.getDateInstance(DateFormat.LONG).format(it) } == day }
    val lines = dayClips.map { i -> tracks[i]?.valid?.map { LatLon(it.lat, it.lon) } ?: emptyList() }
    val cur = dayClips.indexOf(index)
    val gp = tracks[index]?.at(pos / 1000.0)

    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val videoBox = @Composable { mod: Modifier ->
        Box(mod.background(Color.Black)) {
            val showFront = camView != View.Rear || clip.rear == null
            AndroidView(
                factory = { PlayerView(it).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                } },
                update = { it.player = if (showFront) front else rear },
                modifier = Modifier.fillMaxSize().clickable { toggle() },
            )
            if (camView == View.Both && clip.rear != null) {
                AndroidView(
                    factory = { PlayerView(it).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    } },
                    update = { it.player = rear },
                    modifier = Modifier.align(Alignment.BottomEnd).fillMaxWidth(0.33f).aspectRatio(16f / 9f).padding(6.dp)
                        .clickable { camView = View.Rear },
                )
            }
        }
    }

    val controls = @Composable {
        Column(Modifier.padding(horizontal = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(fmt(seeking?.toLong() ?: pos), style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = seeking ?: pos.toFloat(),
                    onValueChange = { seeking = it },
                    onValueChangeFinished = { seeking?.let { seekTo(it.toLong()) }; seeking = null },
                    valueRange = 0f..dur.coerceAtLeast(1).toFloat(),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                Text(fmt(dur), style = MaterialTheme.typography.bodySmall)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { if (index > 0) index-- }) { Icon(Icons.Default.SkipPrevious, "Previous clip") }
                IconButton(onClick = { seekTo((pos - 5000).coerceAtLeast(0)) }) { Icon(Icons.Default.FastRewind, "Back 5 seconds") }
                IconButton(onClick = { toggle() }, Modifier.size(56.dp)) {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Pause" else "Play", Modifier.size(40.dp))
                }
                IconButton(onClick = { seekTo(pos + 5000) }) { Icon(Icons.Default.FastForward, "Forward 5 seconds") }
                IconButton(onClick = { if (index + 1 < clips.size) index++ }) { Icon(Icons.Default.SkipNext, "Next clip") }
            }
            if (clip.rear != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(camView == View.Front, { camView = View.Front }, { Text("Front") })
                FilterChip(camView == View.Rear, { camView = View.Rear }, { Text("Rear") })
                FilterChip(camView == View.Both, { camView = View.Both }, { Text("Both") })
            }
        }
    }

    val info = @Composable {
        Row(Modifier.fillMaxWidth().padding(12.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(gp?.let { "%d".format(it.speedKmh.toInt()) } ?: "–", fontSize = 34.sp, fontWeight = FontWeight.Bold)
            Text(" km/h", Modifier.padding(end = 16.dp))
            Column {
                clip.start?.let {
                    val now = Date(it.time + pos)
                    Text(DateFormat.getTimeInstance(DateFormat.MEDIUM).format(now), fontWeight = FontWeight.Bold)
                    Text(DateFormat.getDateInstance(DateFormat.LONG).format(now), style = MaterialTheme.typography.bodySmall)
                }
                Text(gp?.let { "%.6f, %.6f · %d°".format(it.lat, it.lon, it.heading.toInt()) } ?: "No GPS signal",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    val map = @Composable { mod: Modifier ->
        TileMap(
            tracks = lines, current = cur, car = gp?.let { LatLon(it.lat, it.lon) }, heading = gp?.heading ?: 0.0,
            follow = follow, onFollowChange = { follow = it }, modifier = mod, fitKey = index,
        ) {
            if (!follow) SmallFloatingActionButton(onClick = { follow = true }, Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                Icon(Icons.Default.MyLocation, "Follow car")
            }
        }
    }

    val topBar = @Composable {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                model.screen = if (model.cameFromCamera && model.cam != null) dev.jey.dashgps.Screen.Camera else dev.jey.dashgps.Screen.Start
            }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Column(Modifier.weight(1f)) {
                Text(clip.start?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(it) } ?: clip.name,
                    style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Text("Clip ${index + 1} of ${clips.size}" + if (status.isNotEmpty()) " · $status" else "",
                    style = MaterialTheme.typography.bodySmall, maxLines = 2)
            }
            IconButton(onClick = { showList = true }) { Icon(Icons.AutoMirrored.Filled.List, "All clips") }
        }
    }

    if (landscape) {
        Row(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(Modifier.weight(1.4f).fillMaxHeight()) {
                topBar()
                videoBox(Modifier.weight(1f).fillMaxWidth())
                controls()
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                map(Modifier.weight(1f).fillMaxWidth())
                info()
            }
        }
    } else {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            topBar()
            videoBox(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
            controls()
            info()
            map(Modifier.weight(1f).fillMaxWidth())
        }
    }

    if (showList) {
        ModalBottomSheet(onDismissRequest = { showList = false }) {
            val state = rememberLazyListState(initialFirstVisibleItemIndex = (index - 3).coerceAtLeast(0))
            LazyColumn(state = state) {
                items(clips.indices.toList()) { i ->
                    val c = clips[i]
                    Text(
                        (c.start?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(it) } ?: c.name) +
                            if (c.rear != null) "   (front + rear)" else "",
                        Modifier.fillMaxWidth().clickable { index = i; showList = false }
                            .background(if (i == index) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                            .padding(16.dp, 12.dp),
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

private fun fmt(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}
