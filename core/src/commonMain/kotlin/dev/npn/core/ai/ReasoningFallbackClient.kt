package dev.npn.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject

/**
 * [client] for an endpoint whose models do not all take a reasoning level, which must then be all
 * that [AiRequest.params] holds. OpenAI refuses a level on a model that does not reason, some
 * models refuse one only together with tools or take only some levels, and a model id tells none of
 * that. So a request the endpoint refuses is sent once more without its level.
 *
 * What was refused is remembered for as long as this client lives, or a bulk run would send every
 * document's request twice. A refusal that stays without the level was about something else: it
 * throws, and nothing is remembered.
 */
internal class ReasoningFallbackClient(
    val client: AiClient,
) : AiClient by client {
    private data class Refused(
        val params: JsonObject,
        val withTools: Boolean,
    )

    private val refused = MutableStateFlow(emptySet<Refused>())

    override fun stream(request: AiRequest): Flow<AiStreamEvent> {
        if (!sendsLevel(request)) return client.stream(request.withoutParams())
        // A refusal is the answer's status, so nothing of the answer was emitted before it.
        return client.stream(request).catch { failure ->
            if (!isRefusal(failure)) throw failure
            emitAll(client.stream(request.withoutParams()))
            remember(request)
        }
    }

    override suspend fun reply(request: AiRequest): AiReply {
        if (!sendsLevel(request)) return client.reply(request.withoutParams())
        return try {
            client.reply(request)
        } catch (failure: AiEndpointException) {
            if (!isRefusal(failure)) throw failure
            client.reply(request.withoutParams()).also { remember(request) }
        }
    }

    private fun sendsLevel(request: AiRequest) = request.params.isNotEmpty() && key(request) !in refused.value

    private fun remember(request: AiRequest) = refused.update { it + key(request) }

    private fun key(request: AiRequest) = Refused(request.params, request.tools.isNotEmpty())

    private fun isRefusal(failure: Throwable) = failure is AiEndpointException && failure.status in REFUSALS

    private companion object {
        /** OpenAI's status for a field it does not take, and the one of servers that validate the body first. */
        val REFUSALS = setOf(400, 422)
    }
}
