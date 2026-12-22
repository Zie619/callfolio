package app.callfolio

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Bundle
import app.callfolio.core.Call
import app.callfolio.core.CallStore
import app.callfolio.core.Pipeline
import app.callfolio.core.RecipeStore
import app.callfolio.core.Settings
import app.callfolio.core.SettingsStore
import app.callfolio.core.SpeechModel
import app.callfolio.core.SpeechStore
import app.callfolio.phone.AndroidPhone
import app.callfolio.phone.AudioFiles
import app.callfolio.phone.CheckWorker
import app.callfolio.phone.GoogleDrive
import app.callfolio.phone.KeyVault
import app.callfolio.phone.NoteFolder
import app.callfolio.phone.Transcriber
import app.callfolio.phone.WatchFolder
import app.callfolio.phone.WorkService
import app.callfolio.recorder.RecorderHost
import app.callfolio.recorder.RecorderSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/** The one running app: everything the screens, services and workers share. */
lateinit var app: App
    private set

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings by lazy { SettingsStore(File(filesDir, "settings.json"), Settings(speechModel = suggestedModel())) }
    val recipes by lazy { RecipeStore(File(filesDir, "recipes.json")) }
    val calls by lazy { CallStore(File(filesDir, "calls")) }
    val speech by lazy { SpeechStore(File(noBackupFilesDir, "speech"), scope) }
    val keys by lazy { KeyVault(this) }
    val audio by lazy { AudioFiles(this) }
    val notes by lazy { NoteFolder(this) }
    val drive by lazy { GoogleDrive(this) }
    val watch by lazy { WatchFolder(this) }
    val pipeline by lazy { Pipeline(calls, recipes, settings::value, AndroidPhone(this, Transcriber(this, speech)), scope) }

    /** A call is being worked on or a speech model is arriving. */
    val busy: StateFlow<Boolean> by lazy {
        combine(pipeline.working, speech.flow) { calls, speech -> calls > 0 || speech.downloading != null }
            .distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, false)
    }

    /** Whether a screen of Callfolio is showing. */
    var visible = false
        private set

    /** The accurate model needs a phone with 8 GB of memory, of which Android reports a little less. */
    private fun suggestedModel(): SpeechModel {
        val memory = ActivityManager.MemoryInfo().also(getSystemService(ActivityManager::class.java)::getMemoryInfo).totalMem
        return if (memory > 7_000_000_000) SpeechModel.TURBO else SpeechModel.SMALL
    }

    override fun onCreate() {
        super.onCreate()
        app = this
        getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_WORK, "Working", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CHANNEL_DONE, "Notes that are ready", NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
        registerActivityLifecycleCallbacks(Screens)
        RecorderSync.start(this, Host)
        scope.launch {
            runCatching { audio.recover() } // not worth stopping the app for
            audio.deleteExpired()
            pipeline.resumeUnfinished()
        }
        scope.launch { busy.collect { if (it && visible) WorkService.start(this@App) } }
        CheckWorker.schedule(this)
    }

    /** What the Bluetooth recorder hands over becomes a call like any other. */
    private object Host : RecorderHost {
        override val keepAudioDays: Int get() = app.settings.value.keepAudioDays

        override suspend fun addRecording(file: File, durationSec: Double, recordedAt: Long, originalName: String): Boolean {
            val id = UUID.randomUUID().toString()
            val name = "$id.${file.extension}"
            if (!file.renameTo(File(app.audio.dir, name))) return false
            // When it cannot be stored, the recorder keeps it and it is downloaded again.
            return runCatching { app.pipeline.add(Call(id, recordedAt, System.currentTimeMillis(), "recorder", originalName, name, durationSec)) }.isSuccess
        }
    }

    private object Screens : ActivityLifecycleCallbacks {
        private var showing = 0

        override fun onActivityStarted(activity: Activity) {
            showing++
            app.visible = true
            if (app.busy.value) WorkService.start(app)
            app.scope.launch { app.watch.check() }
        }

        override fun onActivityStopped(activity: Activity) {
            showing--
            app.visible = showing > 0
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    companion object {
        const val CHANNEL_WORK = "work"
        const val CHANNEL_DONE = "done"
    }
}
