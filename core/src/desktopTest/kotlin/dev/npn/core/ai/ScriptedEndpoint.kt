package dev.npn.core.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.npn.core.util.NpnJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.URLProtocol
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import java.net.InetSocketAddress

/** One canned HTTP answer. */
internal data class CannedAnswer(
    val body: String,
    val contentType: String = "application/json",
    val status: Int = 200,
)

/** What an endpoint was asked: everything of a request that tells one client from another. */
internal data class WireRequest(
    val method: String,
    val pathAndQuery: String,
    val headers: Map<String, String>,
    val body: JsonElement,
)

/**
 * A local stand-in for a provider's API that answers each request with the next of [answers] and
 * keeps what it was asked. [FakeSseGateway] replays one body for ever; a tool loop needs a
 * different answer per request.
 */
internal class ScriptedEndpoint : AutoCloseable {
    val answers = ArrayDeque<CannedAnswer>()
    val requests = mutableListOf<WireRequest>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
        server.createContext("/", ::answer)
        server.start()
    }

    /** A base client that sends every request here, whatever host it names. */
    fun transport(): HttpClient {
        val redirect =
            createClientPlugin("redirect-to-scripted-endpoint") {
                on(Send) { request ->
                    request.url.protocol = URLProtocol.HTTP
                    request.url.host = "127.0.0.1"
                    request.url.port = server.address.port
                    proceed(request)
                }
            }
        return HttpClient { install(redirect) }
    }

    private fun answer(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().decodeToString()
        requests +=
            WireRequest(
                method = exchange.requestMethod,
                pathAndQuery = exchange.requestURI.toString(),
                headers =
                    RECORDED_HEADERS
                        .mapNotNull { name -> exchange.requestHeaders.getFirst(name)?.let { name to it } }
                        .toMap(),
                body = if (body.isEmpty()) JsonNull else NpnJson.Lenient.parseToJsonElement(body),
            )
        val canned = answers.removeFirstOrNull() ?: CannedAnswer("""{"error":{"message":"unscripted"}}""", status = 500)
        exchange.responseHeaders.add("Content-Type", canned.contentType)
        // 0 = chunked transfer encoding, which is how a streaming endpoint answers.
        exchange.sendResponseHeaders(canned.status, 0)
        exchange.responseBody.use { it.write(canned.body.toByteArray()) }
    }

    override fun close() = server.stop(0)

    companion object {
        /** What the client for [config] makes of a stream of [body]. */
        suspend fun streamed(
            config: AiConfig,
            body: String,
        ): List<AiStreamEvent> =
            ScriptedEndpoint().use { endpoint ->
                endpoint.answers += CannedAnswer(body, WireFixture.SSE)
                endpoint.transport().use { transport ->
                    AiRuntime.build(config, transport).use { runtime ->
                        runtime.client.stream(AiRequest("system", listOf(AiMessage.User("hi")))).toList()
                    }
                }
            }

        private val RECORDED_HEADERS =
            listOf("accept", "anthropic-version", "authorization", "x-api-key", "x-goog-api-key", "x-opencode-session")
    }
}

/** Whether this runtime speaks the Responses API to its endpoint, and not another. */
internal fun AiRuntime.usesResponsesApi(): Boolean =
    ((client as? ReasoningFallbackClient)?.client ?: client) is ResponsesClient
