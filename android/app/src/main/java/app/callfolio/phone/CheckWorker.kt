package app.callfolio.phone

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.callfolio.app
import app.callfolio.recorder.RecorderSync
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/** Looks for new recordings about twice an hour while Callfolio is closed: in the phone's folder and on the call recorder. */
class CheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // Android gives a worker ten minutes. A call that needs longer goes on next time, or when the app is opened.
        withTimeoutOrNull(9 * 60_000L) {
            coroutineScope {
                launch { app.watch.check() }
                if (RecorderSync.paired.value != null) launch { RecorderSync.backgroundSync() }
            }
            app.audio.deleteExpired()
            app.pipeline.waitUntilIdle()
        }
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<CheckWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build()).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("check", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
