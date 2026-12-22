package app.callfolio.phone

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import app.callfolio.App
import app.callfolio.MainActivity
import app.callfolio.R
import app.callfolio.app
import app.callfolio.core.Call
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import kotlin.math.sqrt

/** Records the microphone, also with the screen off or another app open. */
class RecordService : Service() {
    data class State(
        val starting: Boolean = false,
        val recording: Boolean = false,
        val seconds: Double = 0.0,
        /** 0 to 1. */
        val level: Float = 0f,
        val error: String? = null,
    ) {
        /** Something to show: a stop from the notification closes the panel in the app as well. */
        val isActive: Boolean get() = starting || recording || error != null
    }

    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var id = ""
    private var startedAt = 0L
    private var startedClock = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (recorder == null) begin()
            STOP -> finish(keep = true)
            CANCEL -> finish(keep = false)
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        try {
            startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            id = UUID.randomUUID().toString()
            // AAC without a container: whatever was recorded can be played even if the phone dies in the middle.
            val dest = File(app.audio.dir, "$PREFIX$id.aac")
            file = dest
            current = dest.name
            @Suppress("DEPRECATION")
            recorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioSamplingRate(44_100)
                setAudioEncodingBitRate(64_000)
                setOutputFile(dest.path)
                prepare()
                start()
            }
            startedAt = System.currentTimeMillis()
            startedClock = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            state.value = State(error = "The microphone could not start. Another app may be using it. (${e.message})")
            finish(keep = false)
            return
        }
        state.value = State(recording = true)
        scope.launch {
            while (true) {
                delay(100)
                val loud = recorder?.maxAmplitude ?: break
                state.value = State(recording = true, seconds = (SystemClock.elapsedRealtime() - startedClock) / 1000.0, level = sqrt(loud / 32767f))
            }
        }
    }

    private fun finish(keep: Boolean) {
        val r = recorder
        recorder = null
        // stop() throws when nothing was recorded yet; then the file is empty.
        r?.runCatching { stop() }
        r?.release()
        val f = file
        file = null
        if (f != null) {
            val seconds = if (keep) app.audio.duration(f) else 0.0
            if (seconds > 0.5) {
                app.pipeline.add(Call(id, startedAt, System.currentTimeMillis(), "record", "Recording", f.name, seconds))
                // Before this service ends: afterwards Android would not let a stop from the lock screen start another one.
                WorkService.start(this)
            } else {
                f.delete()
            }
        }
        current = null
        if (state.value.error == null) state.value = State()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // Android is ending the service: keep what there is.
        if (recorder != null) finish(keep = true)
        scope.cancel()
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, RecordService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, App.CHANNEL_WORK).setSmallIcon(R.drawable.ic_wave).setContentTitle("Recording")
            .setUsesChronometer(true).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, "Stop and process", stop).build()).build()
    }

    companion object {
        private const val ID = 2
        private const val START = "start"
        private const val STOP = "stop"
        private const val CANCEL = "cancel"
        const val PREFIX = "recording-"

        /** The file being written, so nobody takes it for a leftover. */
        @Volatile var current: String? = null
            private set
        private val state = MutableStateFlow(State())
        val flow: StateFlow<State> = state

        private fun send(context: Context, action: String) = Intent(context, RecordService::class.java).setAction(action)
        fun start(context: Context) { state.value = State(starting = true); context.startForegroundService(send(context, START)) }
        fun stop(context: Context) { context.startService(send(context, STOP)) }
        fun cancel(context: Context) { if (state.value.recording) context.startService(send(context, CANCEL)) else state.value = State() }
    }
}
