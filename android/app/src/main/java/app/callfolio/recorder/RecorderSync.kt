package app.callfolio.recorder

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

/** The rest of the app, as the recorder part sees it. Both are called on a background thread. */
interface RecorderHost {
    /**
     * Saves a recording as a call. [file] is an .ogg (Opus), .amr or .wav file, and it is the app's from here on:
     * move it or keep it where it is, it is not touched again. [recordedAt] is in epoch milliseconds.
     *
     * Return true only once the recording is safely stored: from then on it may be deleted from the recorder, when it
     * is older than [keepAudioDays]. On false (or an exception) the file is removed and the next sync tries again.
     */
    suspend fun addRecording(file: File, durationSec: Double, recordedAt: Long, originalName: String): Boolean

    /** How long the app keeps audio. 0: forever, and then nothing is deleted from the recorder either. */
    val keepAudioDays: Int
}

/**
 * The paired call recorder, for the whole app. Call [start] once, in Application.onCreate, so that it knows when
 * Callfolio is on screen and so that a background worker finds it ready. It syncs while Callfolio is on screen;
 * for the rest there is [backgroundSync]. The work is in [RecorderCore], on a thread of its own.
 */
object RecorderSync {
    @Serializable
    data class Paired(
        /** The Bluetooth address. */
        val id: String,
        val name: String,
        val family: RecorderFamily,
        val bytesPerSec: Double,
        /** True once Callfolio has downloaded and decoded a recording from it. Deleting waits for this. */
        val verified: Boolean = false,
        val demo: Boolean = false,
    )

    enum class Phase { NOT_PAIRED, BLUETOOTH_OFF, UNAUTHORIZED, SEARCHING, CONNECTING, CONNECTED, SYNCING }

    data class Progress(val title: String, val index: Int, val count: Int, val bytes: Int, val total: Int?) {
        val fraction: Float? get() = total?.takeIf { it > 0 }?.let { (bytes.toFloat() / it).coerceAtMost(1f) }
    }

    data class Options(
        val autoSync: Boolean = true,
        /** Delete saved recordings from the recorder after the keep period. */
        val cleanup: Boolean = false,
        /** esp32 recorders only. */
        val password: String = "888888",
    )

    private val state = RecorderState()
    private var core: RecorderCore? = null
    private var scope: CoroutineScope? = null
    private var dispatcher: CoroutineDispatcher? = null
    private var appContext: Context? = null
    private var host: RecorderHost? = null

    /** For the screen: the app's own setting. */
    internal val keepAudioDays: Int get() = host?.keepAudioDays ?: 0

    val paired: StateFlow<Paired?> = state.paired.asStateFlow()
    val phase: StateFlow<Phase> = state.phase.asStateFlow()
    val radio: StateFlow<Radio> = state.radio.asStateFlow()
    val info: StateFlow<RecorderClient.Info> = state.info.asStateFlow()
    val files: StateFlow<List<RecorderFile>> = state.files.asStateFlow()
    val ledger: StateFlow<RecorderLedger> = state.ledger.asStateFlow()
    val progress: StateFlow<Progress?> = state.progress.asStateFlow()
    val lastSync: StateFlow<Long?> = state.lastSync.asStateFlow()
    val lastError: StateFlow<String?> = state.lastError.asStateFlow()
    val scanResults: StateFlow<List<ScannedRecorder>> = state.scanResults.asStateFlow()
    val scanning: StateFlow<Boolean> = state.scanning.asStateFlow()

    /** Recordings that were already on the recorder at pairing, waiting for [importExisting]. */
    val waitingChoice: StateFlow<Int> = state.waitingChoice.asStateFlow()

    /**
     * The recording the recorder is making right now, as far as Callfolio can tell: the recorder dropped Bluetooth
     * to record, or, on a recorder that stays connected, a file that keeps growing.
     */
    val recordingNow: StateFlow<RecordingDetector.Live?> = state.recordingNow.asStateFlow()
    val options: StateFlow<Options> = state.options.asStateFlow()
    val logLines: StateFlow<List<String>> = state.log.asStateFlow()

    fun start(context: Context, host: RecorderHost) {
        if (scope != null) return
        val app = context.applicationContext
        appContext = app
        this.host = host
        // Bluetooth callbacks, timers and all of the state live on this one thread, so none of it needs locks.
        val handler = Handler(HandlerThread("recorder").apply { start() }.looper)
        val thread = handler.asCoroutineDispatcher("recorder")
        val onError = CoroutineExceptionHandler { _, e -> Log.e("Callfolio", "recorder", e) }
        val s = CoroutineScope(SupervisorJob() + thread + onError)
        dispatcher = thread
        scope = s
        s.launch {
            core = RecorderCore(
                state, s,
                store = PreferencesStore(app.getSharedPreferences("recorder", Context.MODE_PRIVATE)),
                files = RecorderFiles(File(app.filesDir, "recorder")),
                host = host,
                makeLink = { BleLink(app, handler, s) },
                decodes = { withContext(Dispatchers.IO) { AudioCheck.decodes(it) } },
                demoAudio = { demoAudio(app, it) },
            )
        }
        (app as Application).registerActivityLifecycleCallbacks(OnScreen)
    }

    /** Calls into the core from any thread; nothing happens before [start]. */
    private fun onCore(block: suspend RecorderCore.() -> Unit) {
        scope?.launch { core?.block() }
    }

    fun startScan() = onCore { startScan() }
    fun stopScan() = onCore { stopScan() }
    fun pair(r: ScannedRecorder) = onCore { pair(r) }
    fun forget() = onCore { forget() }

    /** Connects to the paired recorder, now or when it comes in range. It does so by itself while Callfolio is on screen. */
    fun connect() = onCore { reconnect() }
    fun sync() = onCore { sync() }

    /** Answer to "import the recordings already on the recorder?". */
    fun importExisting(all: Boolean) = onCore { importExisting(all) }
    fun importOne(f: RecorderFile) = onCore { importOne(f) }

    fun setAutoSync(on: Boolean) = onCore { setOptions(state.options.value.copy(autoSync = on)) }
    fun setCleanup(on: Boolean) = onCore { setOptions(state.options.value.copy(cleanup = on)) }
    fun setPassword(password: String) = onCore { setOptions(state.options.value.copy(password = password)) }

    /** After the user answered Android's permission question. */
    fun permissionsChanged() = onCore { refresh() }

    /**
     * Looks for the paired recorder for 45 seconds and downloads what is new, for at most 9 minutes: Android gives a
     * worker 10. What is left goes on at the next sync. True when it reached the recorder.
     */
    suspend fun backgroundSync(): Boolean {
        val thread = dispatcher ?: return false
        return withContext(thread) { core?.backgroundSync(connectWithin = 45_000, limit = 9 * 60_000) ?: false }
    }

    fun clearLog() = onCore { clearLog() }

    /** The end of the Bluetooth log, short enough to send to another app. */
    suspend fun logText(): String = withContext(Dispatchers.IO) {
        val f = appContext?.let { RecorderFiles(File(it.filesDir, "recorder")).log }
        if (f?.exists() == true) f.readText().takeLast(100_000) else ""
    }

    // MARK: Demo, debug builds only

    /** Pairs with a fake recorder that serves the *.opus40 or *.amr files in the app's DemoRecorder folder. */
    internal fun pairDemo(family: RecorderFamily) = onCore { pairDemo(family) }
    internal fun toggleDemoRecording() = onCore { toggleDemoRecording() }

    private fun demoAudio(app: Context, family: RecorderFamily): List<Pair<Long, ByteArray>> {
        val extension = if (family == RecorderFamily.ESP32) "amr" else "opus40"
        val found = app.getExternalFilesDir("DemoRecorder")?.listFiles { f -> f.extension == extension }.orEmpty().sorted()
        return found.mapIndexed { i, f -> System.currentTimeMillis() - (found.size - i) * 3_600_000L to f.readBytes() }
    }

    /** Knows whether any screen of Callfolio is showing. */
    private object OnScreen : Application.ActivityLifecycleCallbacks {
        private val showing = mutableSetOf<Activity>()

        override fun onActivityStarted(activity: Activity) {
            if (showing.isEmpty()) onCore { appOpened() }
            showing += activity
        }

        override fun onActivityStopped(activity: Activity) {
            if (showing.remove(activity) && showing.isEmpty()) onCore { appClosed() }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    private class PreferencesStore(private val prefs: SharedPreferences) : RecorderStore {
        override fun get(key: String): String? = prefs.getString(key, null)
        override fun set(key: String, value: String?) = prefs.edit().putString(key, value).apply()
    }
}
