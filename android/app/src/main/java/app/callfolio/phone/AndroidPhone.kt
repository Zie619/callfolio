package app.callfolio.phone

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.callfolio.App
import app.callfolio.MainActivity
import app.callfolio.R
import app.callfolio.app
import app.callfolio.core.ApiError
import app.callfolio.core.Call
import app.callfolio.core.CallStatus
import app.callfolio.core.Destination
import app.callfolio.core.Keys
import app.callfolio.core.NoteStyle
import app.callfolio.core.NoteWriter
import app.callfolio.core.Phone
import app.callfolio.core.SavedNote
import app.callfolio.core.SonioxClient
import app.callfolio.core.Transcript

/** What the pipeline asks of the phone. */
class AndroidPhone(private val context: Context, private val transcriber: Transcriber) : Phone {

    override suspend fun transcribe(call: Call, onStatus: (String) -> Unit): Transcript {
        val s = app.settings.value
        val file = app.audio.file(call) ?: throw ApiError.Failed("The audio for this call is gone (deleted after ${s.keepAudioDays} days).")
        if (s.useWhisper) return transcriber.transcribe(file, call.durationSec, s.speechModel, s.spokenLanguage, onStatus)

        val key = app.keys.get(Keys.SONIOX) ?: throw ApiError.MissingKey("Add your Soniox key in Settings, or switch to Whisper, which is free.")
        val client = SonioxClient(key)
        fun forget() = app.calls.update(call.id) { it.copy(remoteJobId = null, remoteFileId = null) }
        var job = call.remoteJobId
        var upload = call.remoteFileId
        if (job == null) {
            // Left by a try that stopped between the upload and the job.
            if (upload != null) client.cleanUp(null, upload)
            onStatus("Uploading to Soniox")
            upload = client.upload(file)
            app.calls.update(call.id) { it.copy(remoteFileId = upload) }
            job = client.createTranscription(upload, s.terms, s.spokenLanguage)
            app.calls.update(call.id) { it.copy(remoteJobId = job) }
        }
        val transcript = try {
            client.waitUntilDone(job, onStatus)
            onStatus("Downloading transcript")
            client.transcript(job)
        } catch (e: ApiError.Http) {
            if (e.status != 404) throw e
            client.cleanUp(null, upload)
            forget()
            throw ApiError.Failed("Soniox no longer has this job. Tap Retry to upload again.")
        } catch (e: ApiError.Failed) {
            // Soniox could not read the file. (A lost connection also ends here: then the job is still there.)
            if (!e.message.orEmpty().startsWith("Could not reach")) {
                client.cleanUp(job, upload)
                forget()
            }
            throw e
        }
        client.cleanUp(job, upload)
        forget()
        return transcript
    }

    override fun writer(): NoteWriter {
        val s = app.settings.value
        return NoteWriter(s.provider.client(s, app.keys), s.provider.label)
    }

    override suspend fun save(call: Call, markdown: String, folder: String, name: String): SavedNote =
        if (app.settings.value.destination == Destination.DRIVE) app.drive.save(markdown, folder, name, call) else app.notes.write(markdown, folder, name, call)

    override fun finished(call: Call, title: String, text: String) {
        val s = app.settings.value
        if (app.visible) {
            if (call.status == CallStatus.SAVED && s.openInObsidian && s.noteStyle == NoteStyle.OBSIDIAN) openInObsidian(context, call)
            return
        }
        val open = Intent(Intent.ACTION_VIEW, Uri.parse("callfolio://call/${call.id}"), context, MainActivity::class.java)
        val n = Notification.Builder(context, App.CHANNEL_DONE).setSmallIcon(R.drawable.ic_wave).setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, call.id.hashCode(), open, PendingIntent.FLAG_IMMUTABLE)).build()
        context.getSystemService(NotificationManager::class.java).notify(call.id.hashCode(), n)
    }

    companion object {
        /** False when Obsidian is not installed. */
        fun openInObsidian(context: Context, call: Call): Boolean {
            val link = NoteFolder.obsidianLink(app.settings.value.folderName ?: return false, call.notePath ?: return false)
            return runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        }
    }
}
