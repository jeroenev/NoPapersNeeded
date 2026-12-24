package dev.npn.core.ai

import dev.npn.core.util.NpnJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import io.ktor.utils.io.readLine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * An AI endpoint refused a request or broke off its answer; [message] is its own text where it gave
 * one, and [status] the HTTP status when that is what told of the failure.
 */
class AiEndpointException(
    message: String,
    val status: Int? = null,
) : Exception(message)

/**
 * The HTTP every AI client speaks: JSON out; JSON, server-sent events or JSON lines back.
 *
 * It derives its client from [base] with `HttpClient.config {}`, so it keeps every plugin [base] has
 * and shares its engine, which stays [base]'s owner's to release.
 *
 * @param baseUrl the server root the paths are appended to. One that is no URL throws here.
 * @param headers what every request carries, the key among it. Never logged, nor part of a failure.
 * @param conversationHeader the header that names the conversation a request belongs to, for a
 *  gateway that refuses a request without one. A request outside a conversation (an edit
 *  suggestion, the model list) carries one id per client: a batch of those shares its system
 *  prompt, so one id helps the gateway's prefix caching.
 */
@OptIn(ExperimentalUuidApi::class)
internal class AiHttp(
    base: HttpClient,
    baseUrl: String,
    private val headers: Map<String, String>,
    private val conversationHeader: String? = null,
) : AutoCloseable {
    private val root = Url(baseUrl).toString().trimEnd('/')
    private val ownConversation = Uuid.random().toString()
    private val http =
        base.config {
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = ANSWER_TIMEOUT_MS
                socketTimeoutMillis = ANSWER_TIMEOUT_MS
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
            }
        }

    suspend fun get(path: String): JsonObject =
        exchange(HttpMethod.Get, path, body = null, conversation = null, read = ::readObject)

    suspend fun post(
        path: String,
        body: JsonObject,
        conversation: String? = null,
    ): JsonObject = exchange(HttpMethod.Post, path, body, conversation, read = ::readObject)

    /**
     * Posts [body] and hands the data of each server-sent event to [onData], until it returns true
     * (the answer is complete, whatever a gateway appends to it) or the stream ends.
     */
    suspend fun postForEvents(
        path: String,
        body: JsonObject,
        conversation: String?,
        onData: suspend (String) -> Boolean,
    ) = exchange(HttpMethod.Post, path, body, conversation, streams = ContentType.Text.EventStream) { response ->
        val channel = response.bodyAsChannel()
        val data = StringBuilder()
        var done = false
        while (!done) {
            val line = channel.readLine()
            if (line != null && line.startsWith(DATA_FIELD)) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.removePrefix(DATA_FIELD).removePrefix(" "))
            } else if (line.isNullOrEmpty()) {
                // A blank line ends an event, and so does the end of the stream.
                done = (data.isNotEmpty() && onData(data.toString())) || line == null
                data.clear()
            }
            // Any other line is a comment (a keep-alive) or an event's name, which its data repeats.
        }
    }

    /** Posts [body] and hands each line of the answer to [onLine], until it returns true or they end. */
    suspend fun postForLines(
        path: String,
        body: JsonObject,
        conversation: String?,
        onLine: suspend (String) -> Boolean,
    ) = exchange(HttpMethod.Post, path, body, conversation) { response ->
        val channel = response.bodyAsChannel()
        var done = false
        while (!done) {
            val line = channel.readLine()
            done = line == null || (line.isNotBlank() && onLine(line))
        }
    }

    private suspend fun <T> exchange(
        method: HttpMethod,
        path: String,
        body: JsonObject?,
        conversation: String?,
        streams: ContentType? = null,
        read: suspend (HttpResponse) -> T,
    ): T =
        http
            .prepareRequest("$root/$path") {
                this.method = method
                accept(ContentType.Application.Json)
                streams?.let(::accept)
                identify(conversation)
                if (body != null) setBody(TextContent(body.toString(), ContentType.Application.Json))
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    val said = serverText(response.bodyAsText()) ?: response.status.description
                    throw AiEndpointException("HTTP ${response.status.value}: $said", response.status.value)
                }
                read(response)
            }

    private fun HttpRequestBuilder.identify(conversation: String?) {
        for ((name, value) in this@AiHttp.headers) header(name, value)
        if (conversationHeader != null) header(conversationHeader, conversation ?: ownConversation)
    }

    private suspend fun readObject(response: HttpResponse): JsonObject = decodeAnswer(response.bodyAsText())

    override fun close() = http.close()

    private companion object {
        const val DATA_FIELD = "data:"

        /** A model that thinks, or a local one on a slow machine, can take minutes to a first word. */
        const val ANSWER_TIMEOUT_MS = 900_000L
        const val CONNECT_TIMEOUT_MS = 60_000L
    }
}

/** How much of an answer that could not be read its failure quotes. */
private const val PREVIEW_CHARS = 200

/**
 * One JSON object of an answer, whole or a frame of a stream. An object that is an error (which a
 * gateway sends with status 200 when it fails mid-stream) throws with the server's text.
 */
internal fun decodeAnswer(text: String): JsonObject {
    val answer = parseOrNull(text) as? JsonObject ?: throw unreadable(text)
    if (answer["error"] !in NO_ERROR) throw AiEndpointException(serverText(text) ?: text.take(PREVIEW_CHARS))
    return answer
}

/** An answer that is not of the shape its endpoint should answer in. */
internal fun unreadable(answer: String) =
    AiEndpointException("Not an answer this app can read: ${answer.trim().take(PREVIEW_CHARS)}")

private val NO_ERROR = listOf(null, JsonNull)

/** An answer that stopped before the endpoint said it was finished. */
internal fun brokenOff() = AiEndpointException("The answer broke off before it was finished")

/**
 * The server's own words in an error [body]: `{"error":{"message":…}}` for most, `{"error":"…"}` for
 * Ollama, `{"message":…}` or `{"detail":…}` for some gateways, else the start of whatever it sent.
 */
private fun serverText(body: String): String? {
    val parsed = parseOrNull(body)
    val answer = ((parsed as? JsonArray)?.firstOrNull() ?: parsed) as? JsonObject
    val error = answer?.get("error")
    val words =
        listOf((error as? JsonObject)?.get("message"), error, answer?.get("message"), answer?.get("detail"))
            .firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.ifBlank { null } }
    return words ?: body.trim().take(PREVIEW_CHARS).ifEmpty { null }
}

private fun parseOrNull(text: String): JsonElement? =
    try {
        NpnJson.Lenient.parseToJsonElement(text)
    } catch (_: SerializationException) {
        null
    }

// What the clients read answers by: a field of another type than expected counts as absent, since
// these come from every server that calls itself compatible.

internal fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject

internal fun JsonObject.objects(key: String): List<JsonObject> =
    (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.flag(key: String): Boolean = (get(key) as? JsonPrimitive)?.booleanOrNull == true

internal fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

/** Whether a tool call's [arguments] are the JSON object they should be. */
internal fun isObject(arguments: String): Boolean = parseOrNull(arguments) is JsonObject

/** [arguments] as the JSON object a request replays; empty when the model wrote something else. */
internal fun argumentsObject(arguments: String): JsonObject =
    parseOrNull(arguments) as? JsonObject ?: JsonObject(emptyMap())

/** What a server that answered 200 failed with, when its answer says so in a field of its own. */
internal fun failedWith(words: String?): AiEndpointException =
    AiEndpointException(words?.ifBlank { null } ?: "The endpoint failed without saying why")
