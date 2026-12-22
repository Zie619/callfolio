package app.callfolio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.IntentCompat
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.callfolio.core.formatClock
import app.callfolio.phone.RecordService
import app.callfolio.recorder.RecorderScreen
import app.callfolio.ui.AppTheme
import app.callfolio.ui.CallScreen
import app.callfolio.ui.CallsScreen
import app.callfolio.ui.LOCAL_NETWORK
import app.callfolio.ui.RecipeScreen
import app.callfolio.ui.RecipesScreen
import app.callfolio.ui.SettingsScreen
import app.callfolio.ui.Small
import app.callfolio.ui.colors
import app.callfolio.ui.isDark
import app.callfolio.ui.usesLocalNetwork
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** A screen another app or a notification asked for. */
    private val wanted = MutableStateFlow<String?>(null)
    private val problems = MutableStateFlow(emptyList<String>())
    private var demo = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Opened again from the list of recent apps, Android hands over the old request: a shared file must not come in twice.
        val again = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !again) receive(intent)
        setContent {
            val settings by app.settings.flow.collectAsState()
            val dark = isDark(settings.appearance)
            AppTheme(dark) {
                val clear = android.graphics.Color.TRANSPARENT
                val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
                LaunchedEffect(dark) { enableEdgeToEdge(bars, bars); window.decorView.setBackgroundColor(if (dark) 0xFF0D1412.toInt() else 0xFFF5F4F0.toInt()) }
                Screens()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme == "callfolio" }?.lastPathSegment?.let { if (app.calls[it] != null) wanted.value = "call/$it" }
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { import(listOf(it)) }
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { import(it) }
        }
        // Debug builds only, for trying the app without a key and for screenshots: see CONTRIBUTING.md.
        if (BuildConfig.DEBUG && intent.getBooleanExtra("demo", false)) {
            demo = true
            Demo.apply()
            intent.getStringExtra("open")?.let { open -> wanted.value = open.toIntOrNull()?.let { "call/${app.calls.calls.value.getOrNull(it)?.id}" } ?: open }
        }
    }

    private fun import(uris: List<Uri>) {
        app.scope.launch {
            // Only what another app shares properly. A file path could point into Callfolio's own private files.
            val failed = uris.filter { it.scheme == "content" && it.authority != "$packageName.share" }.mapNotNull { uri -> runCatching { app.pipeline.add(app.audio.import(uri, "import")) }.exceptionOrNull()?.message }
            problems.value += failed
        }
    }

    @Composable
    private fun Screens() {
        val context = LocalContext.current
        val nav = rememberNavController()
        val route = nav.currentBackStackEntryAsState().value?.destination?.route
        val target by wanted.collectAsState()
        LaunchedEffect(target, route) {
            val t = target ?: return@LaunchedEffect
            if (route == null) return@LaunchedEffect
            wanted.value = null
            if (t in TABS) nav.tab(t) else nav.navigate(t) { launchSingleTop = true }
        }

        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { import(it) }
        var micDenied by remember { mutableStateOf(false) }
        val state by RecordService.flow.collectAsState()
        val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
            if (answers[Manifest.permission.RECORD_AUDIO] == true) RecordService.start(context) else micDenied = true
        }

        // Asked when they start to matter: notifications once there are calls to report on, the home network once a model
        // there has been set up. Android remembers a no.
        val calls by app.calls.calls.collectAsState()
        val settings by app.settings.flow.collectAsState()
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
        LaunchedEffect(route, calls.isEmpty(), settings.watchUri) {
            val needed = buildList {
                if (Build.VERSION.SDK_INT >= 33 && (calls.isNotEmpty() || settings.watchUri != null)) add(Manifest.permission.POST_NOTIFICATIONS)
                if (route != "settings" && usesLocalNetwork(settings)) add(LOCAL_NETWORK)
            }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED && it !in asked }
            if (demo || route == null || needed.isEmpty()) return@LaunchedEffect
            asked += needed
            ask.launch(needed.toTypedArray())
        }

        Scaffold(
            bottomBar = {
                if (route in TABS) NavigationBar(containerColor = colors.surface) {
                    for ((tab, look) in TABS) NavigationBarItem(
                        tab == route, { nav.tab(tab) }, { Icon(look.second, null) }, label = { Text(look.first) },
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = colors.accent, selectedTextColor = colors.accent, indicatorColor = colors.accentTint),
                    )
                }
            },
            contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0),
        ) { inner ->
            NavHost(nav, "calls", Modifier.padding(inner).consumeWindowInsets(inner)) {
                composable("calls") {
                    CallsScreen(
                        demo, onOpen = { nav.navigate("call/$it") }, onSettings = { nav.tab("settings") },
                        onRecord = {
                            askMic.launch(listOfNotNull(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 }).toTypedArray())
                        },
                        onImport = { pick.launch(arrayOf("audio/*", "application/ogg", "video/mp4", "video/3gpp")) },
                    )
                }
                composable("recipes") { RecipesScreen { nav.navigate("recipe/$it") } }
                composable("settings") { SettingsScreen { nav.navigate("recorder") } }
                composable("call/{id}") {
                    // A notification can put another call into this same screen. Nothing of the first may stay behind.
                    val id = it.arguments?.getString("id").orEmpty()
                    key(id) { CallScreen(id) { nav.popBackStack() } }
                }
                composable("recipe/{id}") { RecipeScreen(it.arguments?.getString("id").orEmpty()) { nav.popBackStack() } }
                composable("recorder") { RecorderScreen { nav.popBackStack() } }
            }
        }

        // Stays until the user says what to do with the recording: a stray tap or swipe must not end or hide it.
        if (state.isActive) Dialog(
            { RecordService.cancel(context) }, DialogProperties(dismissOnBackPress = !state.recording, dismissOnClickOutside = false),
        ) {
            RecordPanel(state) { keep -> if (keep) RecordService.stop(context) else RecordService.cancel(context) }
        }
        if (micDenied) Message("Callfolio cannot hear anything", "Allow the microphone for Callfolio in Android's settings, then try again.") { micDenied = false }
        val failed by problems.collectAsState()
        if (failed.isNotEmpty()) Message("Some files were not imported", failed.joinToString("\n")) { problems.value = emptyList() }
    }

    @Composable
    private fun Message(title: String, text: String, onClose: () -> Unit) =
        AlertDialog(onClose, { TextButton(onClose) { Text("OK") } }, title = { Text(title) }, text = { Text(text) })

    private fun NavHostController.tab(route: String) {
        // The list of calls is at the bottom of everything: going there means closing what is on top.
        if (route == "calls" && popBackStack("calls", inclusive = false, saveState = true)) return
        navigate(route) {
            popUpTo("calls") { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    private companion object {
        /** Permissions asked for since the app started, so it asks once and not on every screen. */
        val asked = mutableSetOf<String>()
        val TABS = linkedMapOf(
            "calls" to ("Calls" to Icons.Rounded.GraphicEq),
            "recipes" to ("Recipes" to Icons.AutoMirrored.Rounded.Article),
            "settings" to ("Settings" to Icons.Rounded.Settings),
        )
    }
}

@Composable
private fun RecordPanel(state: RecordService.State, onDone: (keep: Boolean) -> Unit) = Column(
    Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(28.dp)).padding(24.dp), Arrangement.spacedBy(20.dp), Alignment.CenterHorizontally,
) {
    Text(if (state.recording) "RECORDING" else "READY", color = if (state.recording) colors.warn else colors.secondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    Text(formatClock(state.seconds), color = colors.ink, fontSize = 52.sp, fontWeight = FontWeight.SemiBold)
    Box(Modifier.fillMaxWidth().padding(horizontal = 40.dp).height(8.dp).background(colors.accentTint, CircleShape)) {
        Box(Modifier.fillMaxWidth(state.level.coerceIn(0f, 1f)).fillMaxHeight().background(colors.accent, CircleShape))
    }
    if (state.error != null) Small(state.error, color = colors.warnText) else Small("Keeps recording if you lock the phone.")
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        OutlinedButton({ onDone(false) }) { Text("Cancel") }
        Button({ onDone(true) }, enabled = state.recording) { Text("Stop and process") }
    }
}
