package dev.npn.core.ai

import kotlinx.serialization.json.JsonObject

/**
 * One message of a conversation with the model, whichever provider answers it. The system prompt is
 * not one: it is made anew for each turn, never replayed. What is stored of a conversation is
 * [ChatHistoryCodec]'s to say, so these types can change without touching a saved chat.
 */
internal sealed interface AiMessage {
    /** What the user asked. It opens a turn: everything up to the next one answers it. */
    data class User(
        val text: String,
    ) : AiMessage

    /** One response of the model, its [parts] in the order it gave them. */
    data class Assistant(
        val parts: List<AiPart>,
    ) : AiMessage {
        constructor(text: String) : this(listOf(AiPart.Text(text)))

        val text: String get() = parts.filterIsInstance<AiPart.Text>().joinToString("\n") { it.text }

        val toolCalls: List<AiPart.ToolCall> get() = parts.filterIsInstance<AiPart.ToolCall>()
    }

    /** What [tool] answered to the call [callId]. */
    data class ToolResult(
        val callId: String,
        val tool: String,
        val output: String,
    ) : AiMessage
}

/** One part of an [AiMessage.Assistant]. */
internal sealed interface AiPart {
    data class Text(
        val text: String,
    ) : AiPart

    /**
     * What the model thought before it went on. It is only ever sent back to the endpoint it came
     * from, within the turn it belongs to ([ChatHistoryWindow.forRequest]), and never stored:
     * [replay] is what that endpoint's client puts back in the request, and no one else reads it.
     */
    data class Reasoning(
        val replay: JsonObject,
    ) : AiPart

    /**
     * A tool the model asks to run; [arguments] is a JSON object as text. [signature] is Gemini's
     * proof of the thinking behind the call, which it wants back with it; like a [Reasoning] it is
     * not stored.
     */
    data class ToolCall(
        val id: String,
        val name: String,
        val arguments: String,
        val signature: String? = null,
    ) : AiPart
}

/** How many characters of a request this message takes. */
internal val AiMessage.chars: Int
    get() =
        when (this) {
            is AiMessage.User -> text.length
            is AiMessage.ToolResult -> output.length
            is AiMessage.Assistant -> parts.sumOf { it.chars }
        }

private val AiPart.chars: Int
    get() =
        when (this) {
            is AiPart.Text -> text.length
            is AiPart.Reasoning -> replay.toString().length
            is AiPart.ToolCall -> name.length + arguments.length + (signature?.length ?: 0)
        }
