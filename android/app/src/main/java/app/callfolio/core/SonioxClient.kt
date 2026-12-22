package app.callfolio.core

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import kotlin.math.min

/** Soniox speech-to-text in the cloud (https://soniox.com/docs), with speaker labels. Needs a key. */
class SonioxClient(private val apiKey: String, private val base: String = "https://api.soniox.com/v1") {

    private fun request(path: String) = Request.Builder().url("$base/$path").header("Authorization", "Bearer $apiKey")
    private suspend fun json(r: Request): JsonObject = Http.json(Http.send(r, NAME)) ?: throw ApiError.BadResponse(NAME)
    private fun JsonObject.id(): String = str("id") ?: throw ApiError.BadResponse(NAME)

    /** Uploads an audio file as it is and returns its file id. */
    suspend fun upload(file: File): String {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "call.${file.extension}", file.asRequestBody("application/octet-stream".toMediaType()))
        return json(request("files").post(form.build()).build()).id()
    }

    /** Starts a transcription job and returns its id. */
    suspend fun createTranscription(fileId: String, terms: List<String>, language: String?): String {
        val body = buildJsonObject {
            put("model", MODEL)
            put("file_id", fileId)
            put("enable_speaker_diarization", true)
            put("enable_language_identification", true)
            // English words turn up in calls in every language.
            if (language != null) putJsonArray("language_hints") { add(language); if (language != "en") add("en") }
            putJsonObject("context") {
                putJsonArray("general") { addJsonObject { put("key", "domain"); put("value", "Phone calls, meetings and voice notes") } }
                if (terms.isNotEmpty()) putJsonArray("terms") { terms.forEach { add(it) } }
            }
        }
        return json(request("transcriptions").post(body.body()).build()).id()
    }

    /** Polls until the job completes. Throws if Soniox reports a failure. */
    suspend fun waitUntilDone(id: String, onStatus: (String) -> Unit) {
        var wait = 2_000L
        while (true) {
            val o = json(request("transcriptions/$id").build())
            when (o.str("status") ?: throw ApiError.BadResponse(NAME)) {
                "completed" -> return
                "error", "failed" -> throw ApiError.Failed(
                    "Soniox could not transcribe this file: ${o.str("error_message") ?: o.str("error_type") ?: "unknown error"}",
                )
                "queued" -> onStatus("Waiting in the Soniox queue")
                else -> onStatus("Transcribing at Soniox")
            }
            delay(wait)
            wait = min(wait + 1_000, 6_000)
        }
    }

    suspend fun transcript(id: String): Transcript = read(json(request("transcriptions/$id/transcript").build()))

    /** Deletes the job and the uploaded audio from Soniox. Errors are ignored. */
    suspend fun cleanUp(jobId: String?, fileId: String?) {
        if (jobId != null) runCatching { Http.send(request("transcriptions/$jobId").delete().build(), NAME) }
        if (fileId != null) runCatching { Http.send(request("files/$fileId").delete().build(), NAME) }
    }

    companion object {
        const val MODEL = "stt-async-v6"
        private const val NAME = "Soniox"

        fun read(reply: JsonObject): Transcript {
            fun JsonObject.any(key: String) = this[key] as? JsonPrimitive
            val tokens = reply.list("tokens")
            // The language of most of the words, not of the first one.
            val language = tokens.mapNotNull { it.str("language") }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            return segmentsFrom(
                tokens.map {
                    val start = it.any("start_ms")?.intOrNull ?: 0
                    SpeechToken(it.str("text").orEmpty(), start, it.any("end_ms")?.intOrNull ?: start, it.any("speaker")?.contentOrNull)
                },
                "soniox", language?.take(2),
            )
        }
    }
}
