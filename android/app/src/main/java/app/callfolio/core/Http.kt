package app.callfolio.core

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Errors whose message is meant for the person using the app. */
sealed class ApiError(message: String) : Exception(message) {
    class MissingKey(message: String) : ApiError(message)
    class BadResponse(service: String) : ApiError("$service sent a response Callfolio could not read.")
    class Refused(service: String, detail: String) : ApiError("$service declined to work on this call. $detail".trim())
    class Truncated(service: String) : ApiError("$service's answer was cut off (too long). Tap Retry, or pick a model with a larger output.")
    class Failed(message: String) : ApiError(message)
    class NoAudio(file: String) : ApiError("$file has no audio Callfolio can play.")
    class Http(val service: String, val status: Int, val detail: String) : ApiError(
        when (status) {
            401, 403 -> "$service rejected the API key ($status). Check it in Settings."
            429 -> "$service is rate-limiting or out of credit (429). $detail"
            0 -> "$service: $detail"
            else -> "$service error $status: $detail"
        },
    )
}

object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        // An https address must not lead to an http one: the transcript would travel in the clear.
        .followSslRedirects(false)
        .build()

    /** Sends a request and hands the open response to [read]. Cancelling the coroutine drops the connection. */
    suspend fun <T> open(request: Request, service: String, read: (Response) -> T): T = suspendCancellableCoroutine { c ->
        val call = client.newCall(request)
        c.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: okhttp3.Call, e: IOException) = c.resumeWithException(unreachable(service, e))

            override fun onResponse(call: okhttp3.Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (!it.isSuccessful) throw ApiError.Http(service, it.code, message(it.peekBody(100_000).string()))
                        read(it)
                    }
                }
                result.fold({ c.resume(it) }, { c.resumeWithException(if (it is IOException) unreachable(service, it) else it) })
            }
        })
    }

    suspend fun send(request: Request, service: String): String = open(request, service) { it.body.string() }

    fun unreachable(service: String, e: Throwable) =
        ApiError.Failed("Could not reach $service. Check the connection and tap Retry. (${e.message ?: e.javaClass.simpleName})")

    /** Pulls a readable error message out of the common API error shapes. */
    fun message(body: String): String {
        val o = json(body)
        return o.obj("error")?.str("message") ?: o?.str("error_message") ?: o?.str("message") ?: o?.str("error")
            ?: body.take(300).ifBlank { "no details" }
    }

    fun json(text: String): JsonObject? = runCatching { AppJson.parseToJsonElement(text) as? JsonObject }.getOrNull()

    /** The lines after "data:" of a streamed answer, until [each] returns false. */
    fun events(response: Response, each: (String) -> Boolean) {
        val source = response.body.source()
        while (true) {
            val line = source.readUtf8Line() ?: return
            if (line.startsWith("data:") && !each(line.drop(5).trim())) return
        }
    }
}

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject
fun JsonObject.list(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
fun JsonElement.body(): RequestBody = toString().toRequestBody("application/json; charset=utf-8".toMediaType())

/** The same value as plain maps, lists, strings and numbers. */
fun JsonElement.plain(): Any? = when (this) {
    is JsonNull -> null
    is JsonObject -> mapValues { it.value.plain() }
    is JsonArray -> map { it.plain() }
    is JsonPrimitive -> if (isString) content else booleanOrNull ?: longOrNull ?: doubleOrNull
}
