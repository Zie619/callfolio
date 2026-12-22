package app.callfolio.core

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.core.http.StreamResponse
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Claude, through Anthropic's own SDK. */
class ClaudeClient(private val apiKey: String, private val model: String, private val baseUrl: String? = null) : LanguageModel {

    private fun connect(): AnthropicClient = AnthropicOkHttpClient.builder().apiKey(apiKey).timeout(Duration.ofMinutes(20))
        .apply { if (baseUrl != null) baseUrl(baseUrl) }.build()

    /** Runs blocking SDK code off the main thread. Cancelling the coroutine closes the connection. */
    private suspend fun <T> withClient(work: (AnthropicClient, AtomicReference<AutoCloseable?>) -> T): T = suspendCancellableCoroutine { c ->
        val open = AtomicReference<AutoCloseable?>()
        c.invokeOnCancellation { Dispatchers.IO.asExecutor().execute { runCatching { open.get()?.close() } } }
        Dispatchers.IO.asExecutor().execute {
            val result = runCatching {
                val client = connect()
                try { work(client, open) } finally { client.close() }
            }
            result.fold({ c.resume(it) }, { c.resumeWithException(readable(it)) })
        }
    }

    private fun readable(e: Throwable): Throwable = when (e) {
        is ApiError -> e
        is AnthropicServiceException -> ApiError.Http(NAME, e.statusCode(), e.apiMessage().orElse(e.message ?: "no details"))
        else -> Http.unreachable(NAME, e.cause ?: e)
    }

    suspend fun models(): List<String> = withClient { client, _ -> client.models().list().autoPager().map { it.id() } }

    override suspend fun answer(
        system: String, user: String, effort: String, schema: JsonObject, onProgress: (AnswerProgress) -> Unit,
    ): List<String> {
        val format = BetaJsonOutputFormat.Schema.builder()
        for ((key, value) in schema) format.putAdditionalProperty(key, JsonValue.from(value.plain()))
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(64_000)
            .systemOfBetaTextBlockParams(
                listOf(BetaTextBlockParam.builder().text(system).cacheControl(BetaCacheControlEphemeral.builder().build()).build()),
            )
            .addUserMessage(user)
            .outputConfig(
                BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.of(effort))
                    .format(BetaJsonOutputFormat.builder().schema(format.build()).build()).build(),
            )
        // If a safety classifier declines, the API re-runs the request on Anthropic's recommended model.
        // Haiku has no such fallback.
        if ("haiku" !in model) params.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault()

        return withClient { client, open ->
            onProgress(AnswerProgress.Reading)
            client.beta().messages().createStreaming(params.build()).use { stream ->
                open.set(stream)
                read(stream, onProgress)
            }
        }
    }

    private fun read(stream: StreamResponse<BetaRawMessageStreamEvent>, onProgress: (AnswerProgress) -> Unit): List<String> {
        // Text per content block; a "fallback" block marks where another model took over.
        val blocks = sortedMapOf<Long, StringBuilder>()
        var fallback = -1L
        var stop: BetaStopReason? = null
        var why = ""
        var written = 0
        for (event in stream.stream()) {
            event.contentBlockStart().ifPresent {
                if (it.contentBlock().isText()) blocks[it.index()] = StringBuilder()
                if (it.contentBlock().isFallback()) fallback = it.index()
                if (it.contentBlock().isThinking()) onProgress(AnswerProgress.Thinking)
            }
            event.contentBlockDelta().ifPresent { d ->
                d.delta().text().ifPresent {
                    blocks.getOrPut(d.index()) { StringBuilder() }.append(it.text())
                    written += it.text().length
                    if (written % 400 < it.text().length) onProgress(AnswerProgress.Writing(written))
                }
            }
            event.messageDelta().ifPresent { d ->
                d.delta().stopReason().ifPresent { stop = it }
                d.delta().stopDetails().ifPresent { s -> why = s.explanation().orElse(s.category().map { it.toString() }.orElse("")) }
            }
        }
        when (stop) {
            BetaStopReason.REFUSAL -> throw ApiError.Refused(NAME, why)
            BetaStopReason.MAX_TOKENS -> throw ApiError.Truncated(NAME)
            // The answer did not fit the schema; sending the request again can succeed.
            BetaStopReason.SCHEMA_ENFORCEMENT_FAILED -> throw ApiError.BadResponse(NAME)
        }
        // Normal case: one text block. After a mid-answer fallback, prefer what came after the switch.
        val after = blocks.filterKeys { it > fallback }.values.joinToString("")
        return listOf(after, blocks.values.joinToString(""), blocks.values.lastOrNull()?.toString().orEmpty()).filter { it.isNotEmpty() }.distinct()
    }

    companion object {
        private const val NAME = "Claude"

        /** Not the newest Opus: that one needs 30 days of data retention at Anthropic, which some accounts do not allow. */
        const val DEFAULT_MODEL = "claude-opus-5-5"
    }
}

private operator fun <T> java.util.stream.Stream<T>.iterator(): Iterator<T> = iterator()
