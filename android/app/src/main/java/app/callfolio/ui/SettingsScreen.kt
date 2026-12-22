package app.callfolio.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.callfolio.BuildConfig
import app.callfolio.app
import app.callfolio.core.ClaudeClient
import app.callfolio.core.Destination
import app.callfolio.core.Keys
import app.callfolio.core.Provider
import app.callfolio.core.Settings
import app.callfolio.core.SpeechModel
import app.callfolio.recorder.recorderSummary
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

private fun change(block: (Settings) -> Settings) = app.settings.update(block)

@Composable
fun SettingsScreen(onRecorder: () -> Unit) {
    val s by app.settings.flow.collectAsState()
    Scaffold(topBar = { BigTitle("Settings") }, contentWindowInsets = WindowInsets(0)) { inner ->
        Column(
            Modifier.fillMaxSize().padding(inner).imePadding().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 32.dp),
            Arrangement.spacedBy(24.dp),
        ) {
            Section("You", "Tells the model which speaker is you.") { FieldLine("Your name", s.userName) { v -> change { it.copy(userName = v) } } }
            ProviderSection(s)
            SpeechSection(s)
            SavingSection(s)
            CallSourcesSection(s, onRecorder)
            Section("Appearance") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    val all = listOf("dark", "light", "system")
                    Choice(listOf("Dark", "Light", "System"), all.indexOf(s.appearance)) { i -> change { it.copy(appearance = all[i]) } }
                }
            }
            Section("Storage", "After that the audio is deleted. Notes and transcripts stay.") {
                var days by remember { mutableStateOf(s.keepAudioDays.toFloat()) }
                Line { Label("Keep audio ${days.roundToInt()} days") }
                Slider(days, { days = it }, Modifier.padding(horizontal = 16.dp), valueRange = 1f..365f, onValueChangeFinished = { change { it.copy(keepAudioDays = days.roundToInt()) } })
                Line { Label("Audio on this phone"); Value("${app.audio.bytesUsed() / 1_000_000} MB", Modifier.weight(1f)) }
            }
            Small("Callfolio ${BuildConfig.VERSION_NAME}", Modifier.padding(start = 4.dp))
        }
    }
}

// MARK: Who writes the notes

@Composable
private fun ProviderSection(s: Settings) = Section(
    "Who writes the notes",
    when (s.provider) {
        Provider.CLAUDE -> "Your calls go straight from this phone to Anthropic, on your own key. Claude Max, Ultra and Team plans include monthly API credits: claim them on claude.ai and link them to your Console account. Free and Pro plans do not include any, so there you pay per use."
        Provider.LOCAL -> "The transcript goes only to your own computer. Start Ollama with OLLAMA_HOST=0.0.0.0 so the phone can reach it, and with OLLAMA_CONTEXT_LENGTH=32768 or more: with a small context, long calls are cut without warning."
        Provider.CUSTOM -> "Any service with an OpenAI-style chat completions API. The key is optional."
        else -> "The transcript goes straight from this phone to ${s.provider.label}, on your own key."
    },
) {
    PickLine("Provider", Provider.entries.map { it to it.menuTitle }, s.provider) { v -> change { it.copy(provider = v) } }
    // A fresh form per provider, so one provider's draft key never lands in another's.
    key(s.provider) { ProviderFields(s.provider, s) }
    if (s.provider == Provider.CLAUDE) PickLine("Effort", listOf("medium" to "Medium", "high" to "High"), s.effort) { v -> change { it.copy(effort = v) } }
    PickLine("Notes in", listOf(false to "The call's language", true to "English"), s.notesInEnglish) { v -> change { it.copy(notesInEnglish = v) } }
}

@Composable
private fun ProviderFields(p: Provider, s: Settings) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var models by remember { mutableStateOf(emptyList<String>()) }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun load() {
        if (loading) return
        loading = true
        problem = null
        scope.launch {
            runCatching { p.availableModels(app.settings.value, app.keys) }.fold({ models = it }, { models = emptyList(); problem = it.message })
            loading = false
        }
    }
    val askNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { load() }
    fun check() {
        if (usesLocalNetwork(app.settings.value) && context.checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) askNetwork.launch(LOCAL_NETWORK) else load()
    }

    if (p.hasOwnAddress) {
        FieldLine("Address", s.addresses[p.id].orEmpty(), p.addressHint, plain = true, keyboard = KeyboardType.Uri) { v -> change { it.copy(addresses = it.addresses + (p.id to v)) } }
    }
    if (p != Provider.LOCAL) KeyLine(p.id, "API key", p.keyPage?.let { "Create one at $it. It stays encrypted on this phone." } ?: "Only if the service asks for one.", !p.needsKey) { check() }
    fun pick(m: String) = change { it.copy(models = it.models + (p.id to m)) }
    val chosen = s.models[p.id].orEmpty()
    if (models.isEmpty()) {
        FieldLine("Model", chosen, if (p == Provider.CLAUDE) ClaudeClient.DEFAULT_MODEL else "model name", plain = true) { pick(it) }
    } else {
        val first = if (p == Provider.CLAUDE) listOf("" to "Default (${ClaudeClient.DEFAULT_MODEL})") else if (chosen.isEmpty()) listOf("" to "Choose…") else emptyList()
        PickLine("Model", first + (models + chosen).filter { it.isNotEmpty() }.distinct().map { it to it }, chosen) { pick(it) }
    }
    Line({ check() }) {
        Text(if (models.isEmpty()) "Check and list models" else "Refresh the list", Modifier.weight(1f), colors.accent, fontSize = 16.sp)
        if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
    }
    problem?.let { Small(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), colors.warnText) }
}

const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

/** From Android 17 on, reaching another computer in the house needs the user's permission. */
fun usesLocalNetwork(s: Settings): Boolean =
    Build.VERSION.SDK_INT >= 37 && s.provider.hasOwnAddress && runCatching { Provider.isLocal(s.provider.checkedAddress(s).host) }.getOrDefault(false)

/** One API key: whether it is there, and a field to add, replace or remove it. Never shows the key itself. */
@Composable
private fun KeyLine(name: String, title: String, help: String, optional: Boolean = false, onSaved: () -> Unit = {}) {
    var saved by remember { mutableStateOf(app.keys.get(name) != null) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") } // not "saveable": a key must not end up in the app's saved screen state
    var failed by remember { mutableStateOf(false) }
    Line {
        Label(title)
        Row(Modifier.weight(1f), Arrangement.End, Alignment.CenterVertically) {
            if (!editing && (saved || !optional)) {
                Icon(if (saved) Icons.Rounded.CheckCircle else Icons.Rounded.Error, null, Modifier.size(16.dp), tint = if (saved) colors.ok else colors.warn)
                Text(if (saved) " Saved" else " Missing", color = if (saved) colors.ok else colors.warn, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            TextButton({ editing = !editing; draft = ""; failed = false }) { Text(if (editing) "Cancel" else if (saved) "Replace" else "Add") }
        }
    }
    if (editing) Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            draft, { draft = it }, Modifier.fillMaxWidth(), placeholder = { Text("Paste the key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        )
        Small(help)
        if (failed) Small("Android did not store the key. Try again.", color = colors.warnText)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                failed = !app.keys.set(name, draft)
                saved = app.keys.get(name) != null
                if (!failed) { editing = false; draft = ""; onSaved() }
            }, enabled = draft.isNotBlank()) { Text("Save") }
            if (saved) TextButton({ app.keys.set(name, null); saved = false; editing = false }) { Text("Remove", color = colors.warn) }
        }
    }
}

// MARK: Transcription

private val LANGUAGES: List<Pair<String?, String>> = listOf<Pair<String?, String>>(null to "Detect") +
    listOf("en", "he", "ar", "zh", "cs", "nl", "fr", "de", "el", "hi", "hu", "id", "it", "ja", "ko", "pl", "pt", "ro", "ru", "es", "sv", "th", "tr", "uk", "vi")
        .map { it to Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }.sortedBy { it.second }

@Composable
private fun SpeechSection(s: Settings) = Section(
    "Transcription",
    if (s.useWhisper) "The audio never leaves this phone. A long call takes a while; it goes on with the screen off. The model that writes the note uses your names and jargon to fix misheard words."
    else "The audio is uploaded to Soniox and deleted there once the transcript is back. Faster on long calls, and it listens for your names and jargon.",
) {
    PickLine("Transcribe with", listOf(true to "This phone (free)", false to "Soniox (cloud)"), s.useWhisper) { v -> change { it.copy(useWhisper = v) } }
    if (s.useWhisper) {
        PickLine("Speech model", SpeechModel.entries.map { it to it.label }, s.speechModel) { v -> change { it.copy(speechModel = v) } }
        ModelRow(s.speechModel)
    } else {
        KeyLine(Keys.SONIOX, "Soniox key", "Create one at console.soniox.com. It stays encrypted on this phone.")
    }
    PickLine("Language spoken", LANGUAGES, s.spokenLanguage) { v -> change { it.copy(spokenLanguage = v) } }
    FieldLine("Names and jargon", s.vocabulary, "One per line", lines = 3) { v -> change { it.copy(vocabulary = v) } }
}

@Composable
private fun ModelRow(model: SpeechModel) {
    val state by app.speech.flow.collectAsState()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp)) {
        Small(model.detail)
        when {
            state.downloading == model -> {
                Small("Downloading · ${(state.fraction * 100).toInt()}% of ${model.megabytes} MB", color = colors.ink)
                LinearProgressIndicator({ state.fraction }, Modifier.fillMaxWidth())
                TextButton(app.speech::cancel) { Text("Stop") }
            }
            model in state.ready -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp), tint = colors.ok)
                Text(" On this phone", Modifier.weight(1f), colors.ok, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                TextButton({ app.speech.delete(model) }) { Text("Delete", color = colors.warn) }
            }
            else -> Button({ app.speech.download(model) }, enabled = state.downloading == null) { Text("Download · ${model.megabytes} MB") }
        }
        state.error?.let { Small(it, color = colors.warnText) }
    }
}

// MARK: Where notes go

/** The system's folder picker, starting in the main storage. */
@Composable
private fun rememberFolderPicker(onProblem: (String) -> Unit, onPick: (Uri) -> Unit): () -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching { onPick(uri) }.onFailure { onProblem("Could not keep access to that folder: ${it.message}") }
    }
    return {
        try { launcher.launch(DocumentsContract.buildRootUri("com.android.externalstorage.documents", "primary")) }
        catch (_: ActivityNotFoundException) { onProblem("This phone has no folder picker.") }
    }
}

@Composable
private fun SavingSection(s: Settings) {
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    var connecting by remember { mutableStateOf(false) }
    val pick = rememberFolderPicker({ problem = it }) { app.notes.remember(it); problem = null }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        problem = runCatching { app.drive.connected(result.data) }.exceptionOrNull()?.message
        connecting = false
    }
    val drive = s.destination == Destination.DRIVE
    val sub = s.notesFolder + if (s.sortByRecipe) " › the recipe's folder" else ""
    val place = if (drive) "Notes go to ${s.place} › $sub. Callfolio can see only the files it creates there, nothing else in your Drive."
    else "Notes go to ${s.place} › $sub. Pick any folder on this phone, or your Obsidian vault."

    Section("Where notes go", "$place Personal calls, and calls with bank details, ID numbers or passwords, are not saved there. Audio never is.") {
        // A build that is not registered with Google has nothing to choose.
        if (app.drive.isAvailable || drive) {
            PickLine("Save to", listOf(Destination.FOLDER to "A folder", Destination.DRIVE to "Google Drive"), s.destination) { v -> change { it.copy(destination = v) } }
        }
        if (!drive) {
            LinkLine("Folder", s.folderName ?: "Documents › Callfolio", pick)
            if (s.folderUri != null) ActionLine("Use Callfolio's own folder") { app.notes.forget() }
            SwitchLine("Format for Obsidian", s.obsidianStyle) { v -> change { it.copy(obsidianStyle = v) } }
            if (s.obsidianStyle) {
                SwitchLine("Open Obsidian after saving", s.openInObsidian) { v -> change { it.copy(openInObsidian = v) } }
                FieldLine("Extra note properties", s.extraProperties, "One per line, like status: unread", lines = 2, plain = true) { v -> change { it.copy(extraProperties = v) } }
            }
        } else if (s.driveConnected) {
            Line {
                Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp), tint = colors.ok)
                Text("Connected", Modifier.weight(1f), colors.ok, fontSize = 16.sp)
                TextButton({ scope.launch { app.drive.disconnect() } }) { Text("Disconnect", color = colors.warn) }
            }
            PickLine("Save as", listOf(true to "Google Doc", false to "Markdown file"), s.driveAsDoc) { v -> change { it.copy(driveAsDoc = v) } }
        } else {
            ActionLine(if (connecting) "Connecting…" else "Connect Google Drive", !connecting) {
                connecting = true
                problem = null
                scope.launch {
                    runCatching { app.drive.connect() }.fold(
                        { page -> if (page != null) consent.launch(IntentSenderRequest.Builder(page).build()) else connecting = false },
                        { problem = it.message; connecting = false },
                    )
                }
            }
        }
        problem?.let { Small(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), colors.warnText) }
        FieldLine("Subfolder", s.callsFolder, "Calls") { v -> change { it.copy(callsFolder = v) } }
        SwitchLine("Sort into recipe folders", s.sortByRecipe) { v -> change { it.copy(sortByRecipe = v) } }
        SwitchLine("Skip empty or sensitive calls", s.letModelSkip) { v -> change { it.copy(letModelSkip = v) } }
    }
}

// MARK: Where calls come from

@Composable
private fun CallSourcesSection(s: Settings, onRecorder: () -> Unit) {
    var problem by remember { mutableStateOf<String?>(null) }
    val pick = rememberFolderPicker({ problem = it }) { app.watch.remember(it); problem = null }
    Section(
        "Where calls come from",
        "Does your phone record calls itself? Pick the folder where it keeps them, and every new recording becomes a note by itself. The files stay where they are. Recording a call may need the other person's consent where you live.",
    ) {
        LinkLine("Phone's call recordings", s.watchName ?: "Off", pick)
        if (s.watchUri != null) ActionLine("Stop importing them") { app.watch.forget() }
        problem?.let { Small(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), colors.warnText) }
        LinkLine("Bluetooth call recorder", recorderSummary(), onRecorder)
    }
}
