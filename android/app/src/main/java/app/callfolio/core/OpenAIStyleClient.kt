package app.callfolio.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.Request

/** The chat-completions format that OpenAI, Gemini, OpenRouter, Groq, Ollama and LM Studio all accept. */
class OpenAIStyleClient(
    private val service: String, private val address: HttpUrl, private val apiKey: String?, private val model: String,
) : LanguageModel {

    override suspend fun answer(
        system: String, user: String, effort: String, schema: JsonObject, onProgress: (AnswerProgress) -> Unit,
    ): List<String> = try {
        send(system, user, onProgress, buildJsonObject {
            put("type", "json_schema")
            putJsonObject("json_schema") { put("name", "answer"); put("strict", true); put("schema", schema) }
        })
    } catch (e: ApiError.Http) {
        if (e.status != 400 && e.status != 422) throw e
        // Not every model takes a schema. Ask again with the schema in words.
        send("$system\n\nAnswer with one JSON object and nothing else. It must match this JSON Schema:\n$schema", user, onProgress, null)
    }

    private suspend fun send(system: String, user: String, onProgress: (AnswerProgress) -> Unit, format: JsonObject?): List<String> {
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
            putJsonArray("messages") {
                addJsonObject { put("role", "system"); put("content", system) }
                addJsonObject { put("role", "user"); put("content", user) }
            }
            if (format != null) put("response_format", format)
        }
        val r = Request.Builder().url(address.newBuilder().addPathSegments("chat/completions").build())
            .header("Accept", "text/event-stream").post(body.body())
        if (apiKey != null) r.header("Authorization", "Bearer $apiKey")

        onProgress(AnswerProgress.Reading)
        val text = StringBuilder()
        var finish: String? = null
        Http.open(r.build(), service) { response ->
            Http.events(response) { payload ->
                if (payload == "[DONE]") return@events false
                val o = Http.json(payload) ?: return@events true
                o.obj("error")?.let { throw ApiError.Http(service, 0, it.str("message") ?: "stream error") }
                val choice = o.list("choices").firstOrNull() ?: return@events true
                val t = choice.obj("delta")?.str("content").orEmpty()
                if (t.isNotEmpty()) {
                    text.append(t)
                    if (text.length % 400 < t.length) onProgress(AnswerProgress.Writing(text.length))
                }
                choice.str("finish_reason")?.let { finish = it }
                true
            }
        }
        if (finish == "length") throw ApiError.Truncated(service)
        if (finish == "content_filter") throw ApiError.Refused(service, "")
        return listOf(jsonObject(text.toString()), text.toString()).filter { it.isNotEmpty() }
    }

    companion object {
        /** Smaller models wrap JSON in a code fence, a sentence or a <think> block: keep the outermost object. */
        fun jsonObject(text: String): String {
            val s = text.substringAfter("</think>")
            val a = s.indexOf('{')
            val b = s.lastIndexOf('}')
            return if (a in 0..<b) s.substring(a, b + 1) else ""
        }
    }
}
