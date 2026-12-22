package app.callfolio.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Writes notes to the user's Google Drive, as Google Docs or Markdown files. The only permission is `drive.file`:
 * Callfolio can see the files it made itself and nothing else.
 */
class DriveApi(private val token: String, host: String = "https://www.googleapis.com") {
    private val api = "$host/drive/v3/files"
    private val upload = "$host/upload/drive/v3/files"

    data class Saved(val id: String, val link: String?)

    /**
     * Creates the note, or replaces the one written for this call before ([previousId]). [topFolderId] is the
     * "Callfolio" folder, remembered by id so it can be moved or renamed in Drive; [onTopFolder] gets a new one.
     */
    suspend fun save(
        markdown: String, name: String, folder: String, asDoc: Boolean, previousId: String?, topFolderId: String?, onTopFolder: (String) -> Unit,
    ): Saved {
        val title = if (asDoc) name else "$name.md"
        if (previousId != null) {
            val old = ifThere {
                send("PATCH", "$upload/$previousId?uploadType=multipart&fields=id,webViewLink,trashed", buildJsonObject { put("name", title) }, markdown)
            }
            if (old != null && !old.trashed) return saved(old)
        }
        var parent = topFolderId?.takeIf { id -> ifThere { send("GET", "$api/$id?fields=trashed") }?.trashed == false }
            ?: folder("Callfolio", null).also(onTopFolder)
        for (part in folder.split('/')) parent = folder(part, parent)
        val metadata = buildJsonObject {
            put("name", title)
            put("parents", JsonArray(listOf(JsonPrimitive(parent))))
            if (asDoc) put("mimeType", DOC)
        }
        return saved(send("POST", "$upload?uploadType=multipart&fields=id,webViewLink", metadata, markdown))
    }

    private val JsonObject.trashed: Boolean get() = (this["trashed"] as? JsonPrimitive)?.booleanOrNull == true
    private fun saved(o: JsonObject) = Saved(o.str("id") ?: throw ApiError.BadResponse(NAME), o.str("webViewLink"))

    /** Null when the file is not in Drive any more: the user deleted it, so it is written again. */
    private suspend fun ifThere(ask: suspend () -> JsonObject): JsonObject? = try {
        ask()
    } catch (e: ApiError.Http) {
        if (e.status == 404) null else throw e
    }

    private suspend fun folder(name: String, parent: String?): String {
        val quoted = name.replace("\\", "\\\\").replace("'", "\\'")
        val q = "name = '$quoted' and mimeType = '$FOLDER' and trashed = false" + (parent?.let { " and '$it' in parents" } ?: "")
        val url = api.toHttpUrl().newBuilder().addQueryParameter("q", q).addQueryParameter("fields", "files(id)").build()
        send("GET", url.toString()).list("files").firstOrNull()?.str("id")?.let { return it }
        return saved(send("POST", "$api?fields=id", buildJsonObject {
            put("name", name)
            put("mimeType", FOLDER)
            if (parent != null) put("parents", JsonArray(listOf(JsonPrimitive(parent))))
        })).id
    }

    private suspend fun send(method: String, url: String, metadata: JsonObject? = null, markdown: String? = null): JsonObject {
        val body = when {
            metadata == null -> null
            markdown == null -> metadata.body()
            else -> MultipartBody.Builder().setType("multipart/related".toMediaType())
                .addPart(metadata.body())
                .addPart(markdown.toRequestBody("text/markdown; charset=utf-8".toMediaType())).build()
        }
        val r = Request.Builder().url(url).header("Authorization", "Bearer $token").method(method, body).build()
        try {
            return Http.json(Http.send(r, NAME)) ?: throw ApiError.BadResponse(NAME)
        } catch (e: ApiError.Http) {
            if (e.status == 401 || e.status == 403) throw ApiError.Failed("Google Drive refused to save the note. ${e.detail}")
            throw e
        }
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive.file"
        private const val NAME = "Google Drive"
        private const val FOLDER = "application/vnd.google-apps.folder"
        private const val DOC = "application/vnd.google-apps.document"
    }
}
