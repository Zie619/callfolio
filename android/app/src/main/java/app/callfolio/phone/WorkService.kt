package app.callfolio.phone

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import app.callfolio.App
import app.callfolio.MainActivity
import app.callfolio.R
import app.callfolio.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps the phone working on calls and downloads while the screen is off or another app is open. */
class WorkService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var awake: PowerManager.WakeLock? = null
    private var ending: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @OptIn(FlowPreview::class)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(ID, notification("Working on it"), type)
        if (awake == null) {
            awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "callfolio:work").apply { acquire(6 * 60 * 60 * 1000L) }
            val manager = getSystemService(NotificationManager::class.java)
            scope.launch {
                combine(app.calls.calls, app.speech.flow) { calls, speech ->
                    val call = calls.firstOrNull { it.status.isWorking && it.stepDetail != "Waiting" }
                    when {
                        call != null -> call.stepDetail.ifEmpty { "Working on it" }
                        speech.downloading != null -> "Downloading the speech model · ${(speech.fraction * 100).toInt()}%"
                        else -> "Working on it"
                    }
                }.sample(1_000).distinctUntilChanged().collect { if (app.busy.value) manager.notify(ID, notification(it)) }
            }
        }
        // The newest start decides: stopping for an older one would end this service before its work begins.
        ending?.cancel()
        ending = scope.launch {
            withTimeoutOrNull(5_000) { app.busy.first { it } }
            app.busy.first { !it }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    /** Android allows six hours a day. What is left goes on when Callfolio is opened again. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() {
        scope.cancel()
        awake?.takeIf { it.isHeld }?.release()
        awake = null
    }

    private fun notification(text: String): Notification = Notification.Builder(this, App.CHANNEL_WORK)
        .setSmallIcon(R.drawable.ic_wave).setContentTitle("Callfolio").setContentText(text).setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()

    companion object {
        private const val ID = 1

        /** Android refuses this when the app is not on screen; the work then goes on for as long as the app is allowed to live. */
        fun start(context: Context) { runCatching { context.startForegroundService(Intent(context, WorkService::class.java)) } }
    }
}
