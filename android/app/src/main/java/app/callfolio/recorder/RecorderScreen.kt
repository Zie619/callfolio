package app.callfolio.recorder

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.callfolio.BuildConfig
import app.callfolio.recorder.RecorderSync.Phase
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Settings › Call recorder: pairing, status, what is on the recorder, and the Bluetooth log. */
@Composable
fun RecorderScreen(onBack: () -> Unit) {
    var showLog by rememberSaveable { mutableStateOf(false) }
    if (showLog) {
        BackHandler { showLog = false }
        LogScreen(onBack = { showLog = false })
    } else {
        SettingsScreen(onBack, onLog = { showLog = true })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(onBack: () -> Unit, onLog: () -> Unit) {
    val paired by RecorderSync.paired.collectAsState()
    var confirmForget by remember { mutableStateOf(false) }

    val activity = LocalActivity.current
    DisposableEffect(Unit) {
        // Turning the phone also leaves the screen, but only to come straight back.
        onDispose { if (activity?.isChangingConfigurations != true) RecorderSync.stopScan() }
    }
    LifecycleResumeEffect(Unit) {
        // Back from Android's settings, perhaps with the permission.
        if (RecorderSync.phase.value == Phase.UNAUTHORIZED) RecorderSync.permissionsChanged()
        onPauseOrDispose { }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("Call recorder") }, navigationIcon = { BackButton(onBack) }) }) { inner ->
        Column(
            Modifier.fillMaxSize().padding(inner).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            val p = paired
            if (p == null) PairingSections() else PairedSections(p, onForget = { confirmForget = true })
            Section(footer = "Every message to and from the recorder. If something doesn't work, attach it to a GitHub issue. Check it first: it holds the times of your recordings.") {
                Row(
                    Modifier.fillMaxWidth().clickable(onClick = onLog).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Bluetooth log", Modifier.weight(1f))
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    if (confirmForget) AlertDialog(
        onDismissRequest = { confirmForget = false },
        title = { Text("Forget this recorder?") },
        text = { Text("Callfolio stops syncing with it. Nothing is deleted from the recorder or from Callfolio.") },
        confirmButton = {
            TextButton(onClick = {
                confirmForget = false
                RecorderSync.forget()
            }) { Text("Forget", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
    )
}

// MARK: Permissions

/** Does something that needs Bluetooth, after asking for the permission if it is missing. */
private class BluetoothAsk(val denied: Boolean, val then: (() -> Unit) -> Unit)

@Composable
private fun rememberBluetoothAsk(): BluetoothAsk {
    val context = LocalContext.current
    var denied by rememberSaveable { mutableStateOf(false) }
    var waiting by remember { mutableStateOf<(() -> Unit)?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        denied = !RecorderPermissions.granted(context)
        if (!denied) {
            RecorderSync.permissionsChanged()
            waiting?.invoke()
        }
        waiting = null
    }
    LifecycleResumeEffect(Unit) {
        if (RecorderPermissions.granted(context)) denied = false
        onPauseOrDispose { }
    }
    return BluetoothAsk(denied) { action ->
        if (RecorderPermissions.granted(context)) {
            action()
        } else {
            waiting = action
            ask.launch(RecorderPermissions.needed)
        }
    }
}

@Composable
private fun NotAllowed() {
    val context = LocalContext.current
    Warning(
        if (Build.VERSION.SDK_INT >= 31) "Callfolio is not allowed to use Bluetooth. Turn on \"Nearby devices\" for Callfolio in Android's settings."
        else "Android counts looking for Bluetooth devices as using your location. Allow Location for Callfolio in Android's settings. Callfolio uses it only to find the recorder."
    )
    OutlinedButton(onClick = {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
    }) { Text("Open settings") }
}

@SuppressLint("MissingPermission")   // Only shown when Bluetooth may be used and is off.
@Composable
private fun BluetoothOff() {
    val turnOn = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
    Warning("Bluetooth is off.")
    OutlinedButton(onClick = { turnOn.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }) { Text("Turn on Bluetooth") }
}

/** Before Android 12, looking for Bluetooth devices finds nothing while Location is switched off. */
private fun locationIsOff(context: Context) =
    Build.VERSION.SDK_INT < 31 && context.getSystemService(LocationManager::class.java)?.isLocationEnabled == false

// MARK: Not paired

@Composable
private fun PairingSections() {
    val context = LocalContext.current
    val scanning by RecorderSync.scanning.collectAsState()
    val phase by RecorderSync.phase.collectAsState()
    val radio by RecorderSync.radio.collectAsState()
    val error by RecorderSync.lastError.collectAsState()
    val results by RecorderSync.scanResults.collectAsState()
    val bluetooth = rememberBluetoothAsk()

    Section {
        Icon(Icons.AutoMirrored.Filled.BluetoothSearching, contentDescription = null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
        Text("Pair your call recorder", style = MaterialTheme.typography.titleLarge)
        Hint("Turn the recorder on and keep it near the phone. Close the recorder's own app first: it can only talk to one app at a time. After pairing, Callfolio downloads new calls on its own and sends them through transcription and the summary.")
        Button(onClick = { if (scanning) RecorderSync.stopScan() else bluetooth.then { RecorderSync.startScan() } }, Modifier.fillMaxWidth()) {
            Icon(if (scanning) Icons.Filled.Stop else Icons.Filled.Search, contentDescription = null)
            Text(if (scanning) "Stop looking" else "Find recorder", Modifier.padding(start = 8.dp))
        }
        when {
            bluetooth.denied || phase == Phase.UNAUTHORIZED -> NotAllowed()
            scanning && radio == Radio.OFF -> BluetoothOff()
            scanning && radio == Radio.UNSUPPORTED -> Warning("This device has no Bluetooth that a recorder can use.")
            scanning && locationIsOff(context) -> Warning("Turn on Location. This version of Android finds no Bluetooth devices without it. Callfolio does not use your location.")
        }
        if (phase == Phase.CONNECTING) Busy("Connecting…")
        error?.let { Warning(it) }
    }

    if (scanning || results.isNotEmpty()) Nearby(results, scanning)

    if (BuildConfig.DEBUG) Section("Testing", "Debug builds only. A pretend recorder that serves the files in the app's DemoRecorder folder.") {
        TextButton(onClick = { RecorderSync.pairDemo(RecorderFamily.SZ2) }) { Text("Demo recorder, Opus (S100525)") }
        TextButton(onClick = { RecorderSync.pairDemo(RecorderFamily.ESP32) }) { Text("Demo recorder, AMR (FOCASE)") }
    }
}

@Composable
private fun Nearby(results: List<ScannedRecorder>, scanning: Boolean) {
    var showOthers by rememberSaveable { mutableStateOf(false) }
    val (known, others) = results.sortedByDescending { it.rssi }.partition { it.family != null }
    Section(
        "Nearby",
        "Callfolio knows the names X100524, S100524, S100525, SmartLink_BLE, Voice_Recorder and FOCASE. If yours has another name, find it under other devices.",
    ) {
        if (known.isEmpty()) if (scanning) Busy("Looking for a FOCASE recorder…") else Hint("No recorder found.")
        known.forEach { ScanRow(it) }
        ToggleRow("Show other Bluetooth devices", showOthers) { showOthers = it }
        if (showOthers) others.forEach { ScanRow(it) }
    }
}

@Composable
private fun ScanRow(r: ScannedRecorder) {
    Row(
        Modifier.fillMaxWidth().clickable { RecorderSync.pair(r) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(r.name)
            Hint(r.family?.let { "FOCASE recorder · ${it.label} · ${it.audioLabel}" } ?: "Unknown device")
        }
        SignalBars(r.rssi)
    }
}

// MARK: Paired

@Composable
private fun PairedSections(paired: RecorderSync.Paired, onForget: () -> Unit) {
    val context = LocalContext.current
    val phase by RecorderSync.phase.collectAsState()
    val info by RecorderSync.info.collectAsState()
    val recording by RecorderSync.recordingNow.collectAsState()
    val progress by RecorderSync.progress.collectAsState()
    val error by RecorderSync.lastError.collectAsState()
    val waiting by RecorderSync.waitingChoice.collectAsState()
    val lastSync by RecorderSync.lastSync.collectAsState()
    val options by RecorderSync.options.collectAsState()
    val connected = phase == Phase.CONNECTED || phase == Phase.SYNCING

    if (waiting > 0) ImportQuestion(waiting)

    Section {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Dot(
                when {
                    recording != null -> MaterialTheme.colorScheme.error
                    connected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.outline
                }
            )
            Text(paired.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            info.battery?.let {
                Text("Battery $it%", style = MaterialTheme.typography.labelLarge,
                    color = if (it > 20) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
            }
        }
        val r = recording
        when {
            r != null -> RecordingNow(r)
            phase == Phase.UNAUTHORIZED -> {
                val bluetooth = rememberBluetoothAsk()
                if (bluetooth.denied) NotAllowed() else {
                    Hint("Callfolio needs your permission to use Bluetooth.")
                    OutlinedButton(onClick = { bluetooth.then { RecorderSync.permissionsChanged() } }) { Text("Allow Bluetooth") }
                }
            }
            phase == Phase.BLUETOOTH_OFF -> BluetoothOff()
            else -> Hint(
                when (phase) {
                    Phase.CONNECTING -> "Connecting…"
                    Phase.CONNECTED -> "Connected. New calls download on their own."
                    Phase.SYNCING -> "Checking for new recordings…"
                    else -> "Waiting for it. Callfolio connects when the recorder is on and nearby."
                }
            )
        }
        progress?.let { Downloading(it) }
        error?.let { Warning(it) }
        Button(onClick = { RecorderSync.sync() }, Modifier.fillMaxWidth(), enabled = phase == Phase.CONNECTED) {
            Icon(Icons.Filled.Sync, contentDescription = null)
            Text(if (phase == Phase.SYNCING) "Syncing…" else "Sync now", Modifier.padding(start = 8.dp))
        }
    }

    Section("Recorder") {
        Fact("Type", "${paired.family.label} · ${paired.family.audioLabel}")
        info.freeMB?.let { free -> Fact("Free space", listOfNotNull(gb(free), info.totalMB?.let(::gb)).joinToString(" of ")) }
        info.firmware?.let { Fact("Firmware", it) }
        Fact("Last sync", lastSync?.let { ago(it) } ?: "Never")
        if (paired.family == RecorderFamily.ESP32) Password(options.password)
    }

    val days = RecorderSync.keepAudioDays
    Section(footer = cleanupFooter(paired, days)) {
        ToggleRow("Sync automatically", options.autoSync, RecorderSync::setAutoSync)
        if (days > 0) ToggleRow("Delete from the recorder after $days days", options.cleanup, RecorderSync::setCleanup)
    }

    OnTheRecorder(connected)

    Section { TextButton(onClick = onForget) { Text("Forget this recorder", color = MaterialTheme.colorScheme.error) } }

    if (BuildConfig.DEBUG && paired.demo) Section("Testing", "Debug builds only. The demo recorder writes a growing file, as a real one does while recording.") {
        TextButton(onClick = { RecorderSync.toggleDemoRecording() }) {
            Text(if (recording != null) "Stop pretend recording" else "Start pretend recording")
        }
    }
}

@Composable
private fun OnTheRecorder(connected: Boolean) {
    val files by RecorderSync.files.collectAsState()
    val ledger by RecorderSync.ledger.collectAsState()
    Section(if (files.isEmpty()) "On the recorder" else "On the recorder (${files.size})") {
        if (files.isEmpty()) Hint(if (connected) "No recordings." else "Connect to see what is on the recorder.")
        files.sortedByDescending { it.recordedAt ?: Long.MIN_VALUE }.forEach { FileRow(it, ledger[it.key]?.state) }
    }
}

@Composable
private fun FileRow(file: RecorderFile, state: RecorderLedger.State?) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(file.recordedAt?.let { DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL) } ?: file.title)
            Hint(listOfNotNull(
                file.durationSec.takeIf { it > 0 }?.let { DateUtils.formatElapsedTime(it.toLong()) },
                file.size?.let { Formatter.formatShortFileSize(context, it.toLong()) },
                file.title.takeIf { file.recordedAt != null },
            ).joinToString(" · "))
        }
        when (state) {
            RecorderLedger.State.IMPORTED -> StateLabel("In Callfolio", MaterialTheme.colorScheme.onSurfaceVariant)
            RecorderLedger.State.UNDECODABLE -> StateLabel("Can't decode", MaterialTheme.colorScheme.error)
            RecorderLedger.State.DELETED -> StateLabel("Deleted", MaterialTheme.colorScheme.onSurfaceVariant)
            RecorderLedger.State.SKIPPED -> OutlinedButton(onClick = { RecorderSync.importOne(file) }) { Text("Import") }
            RecorderLedger.State.NEW, null -> StateLabel("New", MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun Password(saved: String) {
    // Its own copy while typing: the saved one comes back a moment later.
    var text by rememberSaveable { mutableStateOf(saved) }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it.filter(Char::isDigit).take(6)
            RecorderSync.setPassword(text)
        },
        label = { Text("Password") },
        placeholder = { Text("888888") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun cleanupFooter(p: RecorderSync.Paired, days: Int): String {
    if (days <= 0) return "Callfolio keeps audio forever, so it never deletes anything from the recorder."
    val s = "Callfolio deletes only recordings it has downloaded and saved, once they are $days days old (the same period as the audio on this phone). Nothing else is ever deleted."
    return if (p.verified) s else "$s Starts after Callfolio has downloaded its first recording from this recorder."
}

private fun gb(mb: Double) = "%.1f GB".format(mb / 1024)

private fun ago(at: Long): String {
    val now = System.currentTimeMillis()
    return if (now - at < DateUtils.MINUTE_IN_MILLIS) "Just now"
    else DateUtils.getRelativeTimeSpanString(at, now, DateUtils.MINUTE_IN_MILLIS).toString()
}

// MARK: For other screens

/** For the list of calls: the recorder is recording, waits for an answer, or is downloading. Shows nothing otherwise. */
@Composable
fun RecorderBanner() {
    val recording by RecorderSync.recordingNow.collectAsState()
    val waiting by RecorderSync.waitingChoice.collectAsState()
    val progress by RecorderSync.progress.collectAsState()
    val r = recording
    val p = progress
    when {
        r != null -> Section {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Dot(MaterialTheme.colorScheme.error)
                RecordingNow(r)
            }
        }
        waiting > 0 -> ImportQuestion(waiting)
        p != null -> Section { Downloading(p, "Recorder · downloading") }
    }
}

/** One line for the app's own settings list. */
@Composable
fun recorderSummary(): String {
    val paired by RecorderSync.paired.collectAsState()
    val phase by RecorderSync.phase.collectAsState()
    val recording by RecorderSync.recordingNow.collectAsState()
    val info by RecorderSync.info.collectAsState()
    val name = paired?.name ?: return "Not paired"
    if (recording != null) return "Recording"
    return when (phase) {
        Phase.CONNECTED, Phase.SYNCING -> info.battery?.let { "$name · $it%" } ?: name
        Phase.BLUETOOTH_OFF -> "Bluetooth off"
        else -> "$name · away"
    }
}

@Composable
private fun ImportQuestion(count: Int) {
    Section {
        Text("$count recording${if (count == 1) "" else "s"} already on the recorder", style = MaterialTheme.typography.titleMedium)
        Hint("Import them too, or only calls recorded from now on? Each import is transcribed and summarized.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { RecorderSync.importExisting(true) }) { Text("Import all") }
            OutlinedButton(onClick = { RecorderSync.importExisting(false) }) { Text("Only new ones") }
        }
    }
}

@Composable
private fun Downloading(p: RecorderSync.Progress, what: String = "Downloading") {
    val context = LocalContext.current
    val fraction = p.fraction
    val much = fraction?.let { "${(it * 100).toInt()}%" } ?: Formatter.formatShortFileSize(context, p.bytes.toLong())
    Text("$what ${p.index} of ${p.count} · $much", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    LinearProgressIndicator(progress = { fraction ?: 0f }, Modifier.fillMaxWidth())
}

/** "Recording · 03:12 · since 14:02", with a running timer. */
@Composable
private fun RecordingNow(r: RecordingDetector.Live) {
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(r.key) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val time = DateUtils.formatElapsedTime(((now - r.startedAt) / 1_000).coerceAtLeast(0))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Recording · $time", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
        Text("· since ${DateUtils.formatDateTime(context, r.startedAt, DateUtils.FORMAT_SHOW_TIME)}",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// MARK: Log

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lines by RecorderSync.logLines.collectAsState()
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (lines.size - 1).coerceAtLeast(0))
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Bluetooth log") },
            navigationIcon = { BackButton(onBack) },
            actions = {
                IconButton(onClick = {
                    scope.launch {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, RecorderSync.logText())
                        context.startActivity(Intent.createChooser(send, "Bluetooth log"))
                    }
                }) { Icon(Icons.Filled.Share, contentDescription = "Share") }
                TextButton(onClick = { RecorderSync.clearLog() }) { Text("Clear") }
            },
        )
    }) { inner ->
        SelectionContainer(Modifier.padding(inner)) {
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(lines) { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                        color = if ("error" in line || "failed" in line) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

// MARK: Pieces

@Composable
private fun Section(title: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        title?.let { Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
        footer?.let { Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun ToggleRow(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    // The whole row is the switch, so that TalkBack reads the two as one.
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
private fun Fact(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f))
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Warning(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)

@Composable
private fun StateLabel(text: String, color: Color) = Text(text, style = MaterialTheme.typography.labelLarge, color = color)

@Composable
private fun Busy(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Hint(text)
    }
}

@Composable
private fun Dot(color: Color) = Box(Modifier.size(10.dp).background(color, CircleShape))

@Composable
private fun SignalBars(rssi: Int) {
    val level = if (rssi > -60) 3 else if (rssi > -75) 2 else 1
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for (i in 1..3) {
            Box(Modifier.width(4.dp).height((4 + i * 4).dp)
                .background(if (i <= level) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant))
        }
    }
}

@Composable
private fun BackButton(onBack: () -> Unit) =
    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
