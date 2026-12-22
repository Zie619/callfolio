package app.callfolio.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

sealed interface AnswerProgress {
    data object Reading : AnswerProgress
    data object Thinking : AnswerProgress
    data class Writing(val characters: Int) : AnswerProgress
}

/** Anything that can answer a prompt with JSON in a given shape. [NoteWriter] turns it into notes. */
interface LanguageModel {
    /** One streamed request. Returns the answer's text, best candidate first. */
    suspend fun answer(system: String, user: String, effort: String, schema: JsonObject, onProgress: (AnswerProgress) -> Unit): List<String>
}

/** Who writes the notes. Every provider uses the user's own key, except a model on their own computer. */
@Serializable
enum class Provider(val id: String, val label: String, val menuTitle: String, val keyPage: String?, private val fixedAddress: String?) {
    CLAUDE("claude", "Claude", "Claude (Anthropic)", "platform.claude.com", "https://api.anthropic.com"),
    OPENAI("openai", "OpenAI", "OpenAI", "platform.openai.com", "https://api.openai.com/v1"),
    GEMINI("gemini", "Gemini", "Gemini (Google)", "aistudio.google.com", "https://generativelanguage.googleapis.com/v1beta/openai"),
    OPENROUTER("openrouter", "OpenRouter", "OpenRouter (many models)", "openrouter.ai/keys", "https://openrouter.ai/api/v1"),
    GROQ("groq", "Groq", "Groq", "console.groq.com", "https://api.groq.com/openai/v1"),
    LOCAL("local", "Local model", "On my computer (Ollama, LM Studio)", null, null),
    CUSTOM("custom", "Custom", "Other (OpenAI-style API)", null, null);

    val needsKey: Boolean get() = this != LOCAL && this != CUSTOM

    /** The user types the address: their own computer, or any other service. */
    val hasOwnAddress: Boolean get() = fixedAddress == null
    val addressHint: String get() = if (this == LOCAL) "http://192.168.1.20:11434/v1" else "https://api.example.com/v1"

    fun address(s: Settings): String = fixedAddress ?: s.addresses[id].orEmpty().trim(' ', '/')

    /** The model picked in Settings. Only Claude has a default; the others are picked from the provider's own list. */
    fun model(s: Settings): String = s.models[id].orEmpty().trim().ifEmpty { if (this == CLAUDE) ClaudeClient.DEFAULT_MODEL else "" }

    /** What is still missing before this provider can write a note. */
    fun missing(s: Settings, keys: Keys): String? = when {
        hasOwnAddress && address(s).isEmpty() -> "the address of your model"
        needsKey && keys.get(id) == null -> "your $label API key"
        model(s).isEmpty() -> "a $label model"
        else -> null
    }

    fun client(s: Settings, keys: Keys): LanguageModel {
        missing(s, keys)?.let { throw ApiError.MissingKey("Add $it in Settings.") }
        if (this == CLAUDE) return ClaudeClient(keys.get(id).orEmpty(), model(s))
        return OpenAIStyleClient(label, checkedAddress(s), keys.get(id), model(s))
    }

    /** Calls are private: plain http is fine only for a machine on the user's own network. */
    fun checkedAddress(s: Settings): HttpUrl {
        val url = address(s).toHttpUrlOrNull() ?: throw ApiError.Failed("The model's address is not a valid URL.")
        if (!url.isHttps && !isLocal(url.host)) {
            throw ApiError.Failed("${url.host} is not on your own network, so its address must start with https.")
        }
        return url
    }

    /** The models this key can use, from the provider itself, so the app never ships a stale list. */
    suspend fun availableModels(s: Settings, keys: Keys): List<String> {
        val key = keys.get(id)
        if (needsKey && key == null) throw ApiError.MissingKey("Add your $label API key first.")
        if (this == CLAUDE) return ClaudeClient(key.orEmpty(), "").models()
        val r = Request.Builder().url(checkedAddress(s).newBuilder().addPathSegment("models").build())
        if (key != null) r.header("Authorization", "Bearer $key")
        val reply = Http.json(Http.send(r.build(), label)) ?: throw ApiError.BadResponse(label)
        return reply.list("data").mapNotNull { it.str("id")?.removePrefix("models/") }.sorted()
    }

    companion object {
        fun isLocal(host: String): Boolean {
            val h = host.lowercase()
            if (h == "localhost" || h == "::1" || h.endsWith(".local")) return true
            val p = h.split('.').map { it.toIntOrNull() ?: -1 }
            // A name with no dot ("my-mac") can only be on the local network.
            if (p.size != 4 || p.any { it !in 0..255 }) return '.' !in h && ':' !in h
            return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) ||
                (p[0] == 169 && p[1] == 254) || (p[0] == 100 && p[1] in 64..127) // Tailscale
        }
    }
}
