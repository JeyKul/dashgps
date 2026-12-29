package dev.jey.dashgps

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (android.os.Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else if (dark) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) { App(model) }
            }
        }
    }
}

@Composable
fun App(model: AppModel) {
    when (model.screen) {
        Screen.Start -> StartScreen(model)
        Screen.Camera -> {
            BackHandler { model.disconnect(); model.screen = Screen.Start }
            dev.jey.dashgps.ui.CameraScreen(model)
        }
        Screen.Player -> {
            BackHandler {
                if (model.prep != null) model.cancelDownload()
                else model.screen = if (model.cameFromCamera && model.cam != null) Screen.Camera else Screen.Start
            }
            dev.jey.dashgps.ui.PlayerScreen(model)
        }
    }
}

@Composable
fun StartScreen(model: AppModel) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var scanning by remember { mutableStateOf<String?>(null) }

    fun openClips(load: () -> List<PlayClip>) {
        scanning = "Looking for videos…"
        scope.launch {
            val clips = withContext(Dispatchers.IO) { load() }
            scanning = null
            if (clips.isEmpty()) model.message = "There are no dashcam videos (MP4, MOV or TS) there."
            else model.openPlayer(clips, 0, false)
        }
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        openClips { scanTree(ctx, uri) { n -> scanning = "Looking for videos… $n found" } }
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) openClips { pairUris(ctx, uris) }
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Spacer(Modifier.height(24.dp))
        Text("DashGPS", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "Watch your dashcam videos with the route on a map.",
            style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(40.dp))

        Button(
            onClick = { model.screen = Screen.Camera; model.connect() },
            modifier = Modifier.fillMaxWidth().widthIn(max = 420.dp).heightIn(min = 72.dp),
        ) {
            Icon(Icons.Default.Wifi, null, Modifier.size(28.dp))
            Spacer(Modifier.size(12.dp))
            Column {
                Text("Start with Wi-Fi", style = MaterialTheme.typography.titleMedium)
                Text("Live view, recordings, settings", style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(16.dp))
        OutlinedButton(
            onClick = { pickFolder.launch(null) },
            modifier = Modifier.fillMaxWidth().widthIn(max = 420.dp).heightIn(min = 72.dp),
        ) {
            Icon(Icons.Default.Usb, null, Modifier.size(28.dp))
            Spacer(Modifier.size(12.dp))
            Column {
                Text("Start with USB / SD card", style = MaterialTheme.typography.titleMedium)
                Text("Pick the memory card (card reader or USB) or a folder", style = MaterialTheme.typography.bodySmall)
            }
        }
        TextButton(onClick = { pickFiles.launch(arrayOf("video/*")) }) { Text("Open single videos on this phone") }

        scanning?.let {
            Spacer(Modifier.height(16.dp))
            CircularProgressIndicator()
            Text(it)
        }
        model.message?.let {
            Spacer(Modifier.height(16.dp))
            Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        }

        Spacer(Modifier.height(48.dp))
        Text(
            "Made for RedTiger dashcams. Another camera? Tell us what works, so we can add it.",
            style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
        )
        TextButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(model.issueUrl()))) }) {
            Text("Help support your camera")
        }
    }
}
