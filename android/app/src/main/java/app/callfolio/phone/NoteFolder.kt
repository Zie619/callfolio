package app.callfolio.phone

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import app.callfolio.app
import app.callfolio.core.ApiError
import app.callfolio.core.Call
import app.callfolio.core.NoteFiles
import app.callfolio.core.SavedNote
import java.io.FileNotFoundException

/**
 * Saves notes as files: in Documents/Callfolio, which needs no permission, or in any folder the user picked once in
 * Settings (an Obsidian vault, a synced folder…). Android keeps access to a picked folder until it is given back.
 */
class NoteFolder(private val context: Context) {
    private val resolver get() = context.contentResolver

    // MARK: Picking

    /** Keeps access to a folder from the system picker. An Obsidian vault turns on Obsidian's formatting. */
    fun remember(tree: Uri) {
        resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val old = app.settings.value.folderUri
        val root = DocumentsContract.getTreeDocumentId(tree)
        val vault = children(tree, root).any { it.name == ".obsidian" && it.isFolder }
        app.settings.update { it.copy(folderUri = tree.toString(), folderName = nameOf(tree), obsidianStyle = vault) }
        if (old != null && old != tree.toString()) release(old)
    }

    fun forget() {
        val old = app.settings.value.folderUri ?: return
        app.settings.update { it.copy(folderUri = null, folderName = null, obsidianStyle = false, openInObsidian = false) }
        release(old)
    }

    private fun release(uri: String) {
        if (uri == app.settings.value.watchUri) return
        runCatching { resolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
    }

    fun nameOf(tree: Uri): String {
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return resolver.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Your folder"
    }

    // MARK: Writing

    /**
     * Writes the note. The one written for this call before is replaced, unless the user has edited it since: then it
     * stays and a second one is written. Notes of other calls are never touched.
     */
    fun write(markdown: String, wantedFolder: String, name: String, call: Call): SavedNote {
        val folder = NoteFiles.clean(wantedFolder)
        val hash = NoteFiles.hash(markdown.encodeToByteArray())
        val tree = app.settings.value.folderUri?.let(Uri::parse)
        val old = call.noteUri?.let(Uri::parse)
        val sameRoot = old != null && old.authority == (tree?.authority ?: MediaStore.AUTHORITY) && (tree == null || old.toString().startsWith("$tree/"))
        val untouched = sameRoot && call.noteHash != null && read(old)?.let(NoteFiles::hash) == call.noteHash
        if (untouched && NoteFiles.samePlace(call.notePath, folder, name) && put(old, markdown)) {
            return SavedNote(call.notePath.orEmpty(), call.noteUri, hash = hash)
        }
        val saved = if (tree == null) inDocuments(markdown, folder, name) else inTree(tree, markdown, folder, name)
        // The call moved (new title or recipe): remove the old note so there is one copy.
        if (untouched) remove(old)
        return saved.copy(hash = hash)
    }

    private fun remove(uri: Uri) {
        runCatching { if (uri.authority == MediaStore.AUTHORITY) resolver.delete(uri, null, null) else DocumentsContract.deleteDocument(resolver, uri) }
    }

    /** Runs [work] on a file. Null when the user has deleted, moved or renamed it, which Android reports in three ways. */
    private fun <T> onFile(work: () -> T?): T? = try {
        work()
    } catch (_: FileNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun read(uri: Uri): ByteArray? = onFile { resolver.openInputStream(uri)?.use { it.readBytes() } }

    private fun put(uri: Uri, text: String): Boolean =
        onFile { resolver.openOutputStream(uri, "wt")?.use { it.write(text.encodeToByteArray()) } } != null

    private fun inDocuments(markdown: String, folder: String, name: String): SavedNote {
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val path = "Documents/Callfolio/$folder/"
        val taken = resolver.query(collection, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(path), null)
            ?.use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toSet() }.orEmpty()
        val uri = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, free(name, taken))
            put(MediaStore.MediaColumns.MIME_TYPE, MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
        }) ?: throw ApiError.Failed("Android did not let Callfolio write to Documents.")
        if (!put(uri, markdown)) {
            remove(uri)
            throw ApiError.Failed("The note could not be written to Documents.")
        }
        // Android adds a number itself when a file of another app has the name.
        val actual = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        return SavedNote("$folder/${actual ?: "$name.md"}", uri.toString())
    }

    private fun inTree(tree: Uri, markdown: String, folder: String, name: String): SavedNote {
        try {
            var dir = DocumentsContract.getTreeDocumentId(tree)
            val path = mutableListOf<String>()
            for (part in folder.split('/')) {
                // "calls" and "Calls" are one folder on a phone.
                val there = children(tree, dir).firstOrNull { it.isFolder && it.name.equals(part, ignoreCase = true) }
                dir = there?.id ?: DocumentsContract.getDocumentId(create(tree, dir, Document.MIME_TYPE_DIR, part))
                path += there?.name ?: part
            }
            val file = free(name, children(tree, dir).map { it.name }.toSet())
            val uri = create(tree, dir, MIME, file)
            if (!put(uri, markdown)) {
                remove(uri)
                throw FileNotFoundException()
            }
            return SavedNote((path + file).joinToString("/"), uri.toString())
        } catch (_: SecurityException) {
            throw ApiError.Failed("Callfolio lost access to your notes folder. Pick it again in Settings.")
        } catch (_: FileNotFoundException) {
            throw ApiError.Failed("Your notes folder is not there any more. Pick it again in Settings.")
        } catch (_: IllegalArgumentException) {
            throw ApiError.Failed("Your notes folder is not there any more. Pick it again in Settings.")
        }
    }

    private fun create(tree: Uri, dir: String, mime: String, name: String): Uri =
        DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, dir), mime, name) ?: throw FileNotFoundException()

    private fun free(name: String, taken: Set<String>): String {
        var file = "$name.md"
        var n = 2
        while (taken.any { it.equals(file, ignoreCase = true) }) file = "$name ${n++}.md"
        return file
    }

    // MARK: Reading a picked folder

    class Child(val id: String, val name: String, val isFolder: Boolean, val modified: Long, val size: Long, val mime: String)

    fun children(tree: Uri, dir: String): List<Child> {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)
        return resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir), columns, null, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val mime = c.getString(2).orEmpty()
                    add(Child(c.getString(0), c.getString(1).orEmpty(), mime == Document.MIME_TYPE_DIR, c.getLong(3), c.getLong(4), mime))
                }
            }
        }.orEmpty()
    }

    companion object {
        private const val MIME = "text/markdown"

        /** obsidian://open?vault=…&file=… (opening Obsidian also lets Obsidian Sync upload the note). */
        fun obsidianLink(vault: String, path: String): Uri =
            Uri.parse("obsidian://open?vault=${Uri.encode(vault)}&file=${Uri.encode(path.removeSuffix(".md"))}")
    }
}
