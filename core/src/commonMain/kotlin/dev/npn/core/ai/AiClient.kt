package dev.npn.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/**
 * One call to a model.
 *
 * @param params the request fields that set how the model works (its thinking, its output limit),
 *  as the endpoint names them: they go on top of what the client sends by itself.
 *  [AiProviderClients] makes them, so nothing else knows how a provider spells a reasoning level.
 * @param pageImage a PNG that goes with the last question, for reading a page.
 * @param conversation the chat session this belongs to, for an endpoint that wants to know.
 */
internal class AiRequest(
    val system: String,
    val messages: List<AiMessage>,
    val params: JsonObject = NO_PARAMS,
    val tools: List<ToolSpec> = emptyList(),
    val pageImage: ByteArray? = null,
    val conversation: String? = null,
) {
    /** The characters sent, for an estimate when the provider reports no usage; an image not included. */
    val chars: Int get() = system.length + messages.sumOf { it.chars } + tools.sumOf { it.chars }

    fun withoutParams() = AiRequest(system, messages, NO_PARAMS, tools, pageImage, conversation)

    companion object {
        val NO_PARAMS = JsonObject(emptyMap())
    }
}

/** What a call used by the provider's own count; null where it did not say. */
internal data class AiTokenUsage(
    val input: Long? = null,
    val output: Long? = null,
)

/** One whole response, and what it used. */
internal data class AiReply(
    val message: AiMessage.Assistant,
    val usage: AiTokenUsage,
)

/** What a streamed response is made of: its text as it arrives, and at the end the whole [AiReply]. */
internal sealed interface AiStreamEvent {
    data class TextDelta(
        val text: String,
    ) : AiStreamEvent

    /** The model is writing something that is not shown as it arrives: its thinking, or a tool call. */
    data object Working : AiStreamEvent

    data class Completed(
        val reply: AiReply,
    ) : AiStreamEvent

    companion object {
        /** The event for a frame that added [text] to the answer. */
        fun of(text: String): AiStreamEvent = if (text.isEmpty()) Working else TextDelta(text)
    }
}

/**
 * One endpoint, spoken to in its own wire format: one implementation per format, told apart by
 * [AiProviderClients]. Every failure throws, with the server's own words where it gave any
 * ([AiEndpointException]).
 */
internal interface AiClient : AutoCloseable {
    /**
     * The response as it is written. It ends with [AiStreamEvent.Completed] or it throws: a stream
     * that breaks off must not pass for a finished answer.
     */
    fun stream(request: AiRequest): Flow<AiStreamEvent>

    suspend fun reply(request: AiRequest): AiReply

    /** The ids of the models the endpoint offers. */
    suspend fun models(): List<String>
}
