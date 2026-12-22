package app.callfolio.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import app.callfolio.app
import app.callfolio.core.ApiError
import app.callfolio.core.readJson
import app.callfolio.core.writeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Many Android phones can record calls themselves and keep the files in a folder. The user points Callfolio at that
 * folder once, and new recordings become calls here by themselves. The files stay where they are.
 */
class WatchFolder(private val context: Context) {
    private val lock = Mutex()
    private val seenFile = File(context.filesDir, "watched.json")

    /** Only recordings made from now on are imported. */
    fun remember(tree: Uri) {
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        app.settings.update { it.copy(watchUri = tree.toString(), watchName = app.notes.nameOf(tree), watchSince = System.currentTimeMillis()) }
        CheckWorker.schedule(context)
    }

    fun forget() {
        val old = app.settings.value.watchUri
        app.settings.update { it.copy(watchUri = null, watchName = null) }
        if (old != null && old != app.settings.value.folderUri) {
            runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        CheckWorker.schedule(context)
    }

    /** Imports what is new. Someone who hangs up and opens Callfolio at once waits a few seconds, not until next time. */
    suspend fun check() {
        while (look()) delay(SETTLE)
    }

    /** True when a recording was too fresh to take. */
    private suspend fun look(): Boolean = lock.withLock {
        val s = app.settings.value
        val tree = Uri.parse(s.watchUri ?: return@withLock false)
        var fresh = false
        withContext(Dispatchers.IO) {
            val root = DocumentsContract.getTreeDocumentId(tree)
            val top = runCatching { app.notes.children(tree, root) }.getOrDefault(emptyList())
            // Some phones sort recordings into a folder per contact or per day.
            val files = top.filter { !it.isFolder } + top.filter { it.isFolder }.flatMap { runCatching { app.notes.children(tree, it.id) }.getOrDefault(emptyList()) }
            val seen = seenFile.readJson<Set<String>>().orEmpty().toMutableSet()
            val now = System.currentTimeMillis()
            for (f in files.sortedBy { it.modified }) {
                val isAudio = f.mime.startsWith("audio/") || f.name.substringAfterLast('.').lowercase() in EXTENSIONS
                if (f.isFolder || !isAudio || f.modified < s.watchSince || f.id in seen) continue
                // A file that changed a moment ago may still be growing.
                if (now - f.modified in 0 until SETTLE) { fresh = true; continue }
                try {
                    app.pipeline.add(app.audio.import(DocumentsContract.buildDocumentUriUsingTree(tree, f.id), "phone"))
                } catch (_: ApiError.NoAudio) {
                    // Perhaps a call that is still going on. A day later it is just a broken file.
                    if (now - f.modified < TimeUnit.DAYS.toMillis(1)) continue
                } catch (_: ApiError) {
                    continue // no space, or the folder is out of reach: next time
                }
                // Remembered also after the user deletes the call: once is enough.
                seen += f.id
                seenFile.writeJson(seen.toSet())
            }
        }
        fresh
    }

    private companion object {
        const val SETTLE = 15_000L
        val EXTENSIONS = setOf("m4a", "mp3", "amr", "awb", "3gp", "wav", "ogg", "opus", "aac", "flac")
    }
}
