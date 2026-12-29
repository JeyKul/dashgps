package dev.jey.dashgps.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.jey.dashgps.AppModel
import dev.jey.dashgps.Conn
import dev.jey.dashgps.PlayClip
import dev.jey.dashgps.Screen
import dev.jey.dashgps.cam.liveFrames
import java.text.DateFormat

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraScreen(model: AppModel) {
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(model.message) {
        model.message?.let { snack.showSnackbar(it); model.message = null }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Dashcam over Wi-Fi") },
                navigationIcon = {
                    IconButton(onClick = { model.disconnect(); model.screen = Screen.Start }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (val c = model.conn) {
                is Conn.Connected -> CameraTabs(model, c.liveUrl)
                Conn.Lost -> Centered {
                    CircularProgressIndicator()
                    Text("Connection to the camera lost. Reconnecting when it is back in range…", textAlign = TextAlign.Center)
                }
                else -> ConnectPanel(model)
            }
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) { content() }
}

@Composable
private fun ConnectPanel(model: AppModel) {
    val ctx = LocalContext.current
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Connect to your dashcam", style = MaterialTheme.typography.headlineSmall)
        Text("1. Turn on Wi-Fi on the camera.")
        Text("2. Tap Connect and pick the camera's network (usually REDTIGER-…).")
        Text("Or join it yourself in the phone's Wi-Fi settings (password usually 12345678) and tap Search again. " +
             "If Android warns that the network has no internet, choose to stay connected.",
            style = MaterialTheme.typography.bodyMedium)
        when (val c = model.conn) {
            Conn.Searching -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Spacer(Modifier.width(12.dp))
                Text("Looking for the camera…")
            }
            is Conn.Failed -> Text(c.why, color = MaterialTheme.colorScheme.error)
            else -> {}
        }
        Button(onClick = { model.quickConnect() }, Modifier.fillMaxWidth().height(56.dp), enabled = model.conn != Conn.Searching) {
            Text("Connect")
        }
        OutlinedButton(onClick = { model.conn = Conn.Idle; model.connect() }, Modifier.fillMaxWidth(), enabled = model.conn != Conn.Searching) {
            Text("Search again")
        }
        TextButton(onClick = { ctx.startActivity(Intent(Settings.Panel.ACTION_WIFI)) }) { Text("Open Wi-Fi settings") }
    }
}

@Composable
private fun CameraTabs(model: AppModel, liveUrl: String) {
    var tab by rememberSaveable { mutableStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        // scrollable: tab names keep their full width on narrow phones
        ScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
            listOf("Live", "Recordings", "Settings", "Device").forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, maxLines = 1) })
            }
        }
        when (tab) {
            0 -> LiveTab(model, liveUrl)
            1 -> RecordingsTab(model)
            2 -> SettingsTab(model)
            else -> DeviceTab(model)
        }
    }
}

@Composable
private fun LiveTab(model: AppModel, liveUrl: String) {
    val cam = model.cam ?: return
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(liveUrl) { cam.liveFrames(liveUrl).collect { frame = it } }
    val g = model.live
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text(
            "What the camera sees right now. To watch recordings, open Recordings.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp, 8.dp),
        )
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), contentAlignment = Alignment.Center) {
            val f = frame
            if (f != null) Image(f.asImageBitmap(), "Live view", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            else Text("Connecting to live view…", color = Color.White)
        }
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (model.recording) "● Recording" else "Not recording",
                color = if (model.recording) Color(0xFFD32F2F) else MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text(
                if (g?.fix == true) "%d km/h".format(g.speedKmh.toInt()) else "–",
                fontSize = 28.sp, fontWeight = FontWeight.Bold,
            )
        }
        Text(
            when {
                g == null -> "Waiting for data from the camera…"
                g.fix -> "%d satellites · %.5f, %.5f · %d m".format(g.satellites, g.lat, g.lon, g.altitude.toInt())
                else -> "Waiting for GPS signal (${g.satellites} satellites)"
            },
            Modifier.padding(horizontal = 12.dp),
        )
        g?.let { Text("G-force  X %.2f   Y %.2f   Z %.2f".format(it.gx, it.gy, it.gz), Modifier.padding(12.dp, 4.dp)) }
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { model.toggleRecording() }) { Text(if (model.recording) "Stop recording" else "Start recording") }
            OutlinedButton(onClick = { model.takePhoto() }) { Text("Photo") }
            OutlinedButton(onClick = { model.switchLiveCamera() }) { Text("Front / rear") }
        }
        if (g?.fix == true) {
            TileMap(
                tracks = emptyList(), current = -1, car = LatLon(g.lat, g.lon), heading = g.course,
                follow = follow, onFollowChange = { follow = it },
                modifier = Modifier.fillMaxWidth().height(260.dp),
            )
        } else {
            Text("The map appears as soon as the camera has GPS reception.",
                Modifier.fillMaxWidth().padding(24.dp), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RecordingsTab(model: AppModel) {
    LaunchedEffect(Unit) { model.loadFiles() }
    var chosen by remember { mutableStateOf<PlayClip?>(null) }
    var confirmDelete by remember { mutableStateOf<PlayClip?>(null) }
    val clips = model.camClips
    Column(Modifier.fillMaxSize()) {
        Text(
            "Tap a recording. Play streams it right away (the route appears a moment later). " +
                "Download & show map copies it to the phone first, then plays it with the map.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp, 8.dp),
        )
        if (model.filesStatus.isNotEmpty()) {
            Text(model.filesStatus, Modifier.padding(12.dp, 4.dp))
            if (model.filesLoading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(12.dp, 4.dp))
        }
        if (clips != null) {
            val byDay = clips.reversed().groupBy { it.start?.let { d -> DateFormat.getDateInstance(DateFormat.FULL).format(d) } ?: "Unknown date" }
            LazyColumn(Modifier.weight(1f)) {
                byDay.forEach { (day, list) ->
                    item(key = "h$day") {
                        Text("$day  (${list.size})", Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(12.dp, 8.dp), fontWeight = FontWeight.Bold)
                    }
                    items(list, key = { it.camPath ?: it.name }) { c ->
                        Row(
                            Modifier.fillMaxWidth().clickable { chosen = c }.padding(16.dp, 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(c.start?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(it) } ?: c.name, Modifier.weight(1f))
                            if (c.locked) Icon(Icons.Default.Lock, "Protected", Modifier.size(16.dp))
                            Text(if (c.rearPath != null) "front + rear" else if (c.camPath?.contains("_R/") == true) "rear" else "front",
                                Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall)
                            Text(AppModel.mb(c.size + c.rearSize), style = MaterialTheme.typography.bodySmall)
                        }
                        HorizontalDivider()
                    }
                }
            }
            TextButton(onClick = { model.loadFiles(force = true) }, Modifier.align(Alignment.End)) { Text("Refresh") }
        }
    }
    chosen?.let { c ->
        AlertDialog(
            onDismissRequest = { chosen = null },
            title = { Text(c.start?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(it) } ?: c.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { chosen = null; model.play(c) }, Modifier.fillMaxWidth()) { Text("▶  Play") }
                    OutlinedButton(onClick = { chosen = null; model.downloadAndShow(listOf(c)) }, Modifier.fillMaxWidth()) {
                        Text("Download & show map")
                    }
                    OutlinedButton(onClick = { chosen = null; model.downloadOnly(listOf(c)) }, Modifier.fillMaxWidth()) { Text("Download") }
                    TextButton(onClick = { chosen = null; confirmDelete = c }, Modifier.fillMaxWidth()) {
                        Text("Delete…", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { chosen = null }) { Text("Cancel") } },
        )
    }
    confirmDelete?.let { c ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete recording") },
            text = { Text("Delete this recording from the camera's card? This cannot be undone.") },
            confirmButton = { TextButton(onClick = { confirmDelete = null; model.delete(listOf(c)) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

private val SETTING_NAMES = mapOf(
    "MOVIE_SIZE" to "Video resolution", "MOVIE_CYCLIC_REC" to "Clip length", "MOVIE_AUDIO" to "Record sound",
    "MOVIE_DATEIMPRINT" to "Date and time in the video", "GSENSOR" to "Impact sensor sensitivity", "Speed Unit" to "Speed unit",
    "PARKING_MODE" to "Parking mode",
)
private val OPTION_NAMES = mapOf(
    "OFF" to "Off", "ON" to "On", "LOW" to "Low", "MED" to "Medium", "HIGH" to "High",
    "1MIN" to "1 minute", "3MIN" to "3 minutes", "5MIN" to "5 minutes",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsTab(model: AppModel) {
    LaunchedEffect(Unit) { model.loadSettings() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Changing a setting pauses recording for a moment.", style = MaterialTheme.typography.bodySmall)
        if (model.menu.isEmpty()) CircularProgressIndicator()
        for (item in model.menu) {
            var open by remember { mutableStateOf(false) }
            val cur = item.options.firstOrNull { it.first == model.settingValues[item.cmd] }
            ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }) {
                OutlinedTextField(
                    value = cur?.let { OPTION_NAMES[it.second] ?: it.second } ?: "",
                    onValueChange = {}, readOnly = true,
                    label = { Text(SETTING_NAMES[item.name] ?: item.name) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
                    modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                )
                ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    for ((idx, label) in item.options) {
                        DropdownMenuItem(text = { Text(OPTION_NAMES[label] ?: label) }, onClick = {
                            open = false
                            model.setSetting(item.cmd, idx)
                        })
                    }
                }
            }
        }
        OutlinedButton(onClick = { model.syncClock() }) { Text("Set camera clock to the phone's time") }
    }
}

@Composable
private fun DeviceTab(model: AppModel) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { model.loadDevice() }
    var wifiDialog by remember { mutableStateOf(false) }
    var danger by remember { mutableStateOf<String?>(null) }
    var fileConfirm by remember { mutableStateOf<Uri?>(null) }
    val pickFw = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> fileConfirm = uri }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for ((k, v) in model.deviceInfo) Row {
            Text("$k:", Modifier.width(110.dp), fontWeight = FontWeight.Bold)
            Text(v)
        }
        model.firmware?.let { Text("Model: ${it.model}", style = MaterialTheme.typography.bodySmall) }
        HorizontalDivider()
        Text("Firmware", style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = { model.checkFirmware() }) { Text("Check for firmware update") }
        OutlinedButton(onClick = { pickFw.launch(arrayOf("*/*")) }) { Text("Install firmware from file…") }
        if (model.fwStatus.isNotEmpty()) Text(model.fwStatus)
        model.fwProgress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
        val offer = model.fwOffer
        if (offer != null && offer.status == 1 && offer.url.isNotEmpty() && model.fwProgress == null) {
            if (offer.desc.isNotEmpty()) Text(offer.desc, style = MaterialTheme.typography.bodySmall)
            Button(onClick = { danger = "update" }) { Text("Download and install") }
        }
        HorizontalDivider()
        OutlinedButton(onClick = { wifiDialog = true }) { Text("Change Wi-Fi name and password…") }
        OutlinedButton(onClick = { danger = "format" }) { Text("Format SD card…") }
        OutlinedButton(onClick = { danger = "reset" }) { Text("Factory reset…") }
        HorizontalDivider()
        TextButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(model.issueUrl()))) }) {
            Text("Something does not work with your camera? Report it")
        }
    }

    if (wifiDialog) WifiDialog(onDismiss = { wifiDialog = false }) { n, p -> wifiDialog = false; model.changeWifi(n, p) }
    when (danger) {
        "format" -> ConfirmWord("Format SD card", "This erases ALL recordings on the camera's card, including protected ones.", "FORMAT",
            { danger = null }) { danger = null; model.formatCard() }
        "reset" -> ConfirmWord("Factory reset", "All camera settings go back to factory defaults, including the Wi-Fi name and password. " +
            "Recordings stay on the card.", "RESET", { danger = null }) { danger = null; model.factoryReset() }
        "update" -> AlertDialog(
            onDismissRequest = { danger = null },
            title = { Text("Install firmware") },
            text = { Text("Recording stops. Keep the camera powered until it has restarted on its own, this can take a few minutes. " +
                "Losing power during the update can make the camera unusable.") },
            confirmButton = { TextButton(onClick = { danger = null; model.installOnlineUpdate() }) { Text("Install") } },
            dismissButton = { TextButton(onClick = { danger = null }) { Text("Cancel") } },
        )
    }
    fileConfirm?.let { uri ->
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "firmware.bin"
        ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
        val expected = model.firmware?.targetName
        val mismatch = expected != null && !name.equals(expected, ignoreCase = true)
        ConfirmWord(
            if (mismatch) "Firmware for another camera?" else "Install firmware",
            (if (mismatch) "Your camera expects a file named $expected, but you chose $name. Firmware for another model can make the camera unusable.\n\n" else "") +
                "Keep the camera powered until it has restarted on its own.",
            "INSTALL", { fileConfirm = null },
        ) { fileConfirm = null; model.installFromUri(uri, name) }
    }
}

@Composable
private fun ConfirmWord(title: String, text: String, word: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text)
                Text("Type $word to confirm:")
                OutlinedTextField(typed, { typed = it }, singleLine = true)
            }
        },
        confirmButton = { TextButton(onClick = onConfirm, enabled = typed.trim().equals(word, true)) { Text(title) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun WifiDialog(onDismiss: () -> Unit, onOk: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    val okChars = Regex("^[A-Za-z0-9_\\-.]+$")
    val nameOk = name.isNotBlank() && okChars.matches(name.trim())
    val passOk = pass.isEmpty() || (pass.length >= 8 && okChars.matches(pass))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change Wi-Fi name and password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Afterwards the camera restarts its Wi-Fi. Connect the phone to the new network.")
                OutlinedTextField(name, { name = it }, label = { Text("Network name") }, singleLine = true, isError = name.isNotEmpty() && !nameOk)
                OutlinedTextField(pass, { pass = it }, label = { Text("Password (at least 8 characters)") }, singleLine = true, isError = !passOk)
                Text("Letters, digits, '-', '_' and '.' only.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { onOk(name.trim(), pass) }, enabled = nameOk && passOk) { Text("Change") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
