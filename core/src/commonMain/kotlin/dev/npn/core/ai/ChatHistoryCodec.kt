package dev.npn.core.ai

import dev.npn.core.util.NpnJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull

/**
 * How a conversation is stored: `{"version":1,"messages":[…]}`, questions, answers, tool calls and
 * tool results. A model's reasoning is not stored: it is never shown, and never replayed after its
 * own turn ([ChatHistoryWindow]).
 *
 * The names in the stored classes are the format. A key a reader does not know is ignored, and lost
 * when that reader stores the chat again, so raise [VERSION] for anything an older build must not
 * drop, and keep reading every earlier version.
 */
internal object ChatHistoryCodec {
    private const val VERSION = 1

    private val json = NpnJson.Persisted

    fun encode(messages: List<AiMessage>): String =
        json.encodeToString(StoredChat.serializer(), StoredChat(VERSION, messages.mapNotNull(::toStored)))

    /**
     * The conversation [stored] holds, in this format or the one of builds up to 0.2.1
     * ([LegacyChatHistory]). Throws on anything else, a newer build's version included: the caller
     * must not mistake it for an empty conversation and store over it.
     */
    fun decode(stored: String): List<AiMessage> =
        when (val element = json.parseToJsonElement(stored)) {
            is JsonArray -> {
                LegacyChatHistory.decode(element)
            }

            else -> {
                val version = ((element as? JsonObject)?.get("version") as? JsonPrimitive)?.intOrNull
                if (version != VERSION) {
                    throw SerializationException("This build cannot read a chat stored as version $version")
                }
                json.decodeFromJsonElement<StoredChat>(element).messages.map(::fromStored)
            }
        }

    /** Null for a response with nothing to store in it. */
    private fun toStored(message: AiMessage): StoredMessage? =
        when (message) {
            is AiMessage.User -> {
                StoredMessage.User(message.text)
            }

            is AiMessage.Assistant -> {
                message.parts
                    .mapNotNull(::toStored)
                    .ifEmpty { null }
                    ?.let(StoredMessage::Assistant)
            }

            is AiMessage.ToolResult -> {
                StoredMessage.ToolResult(message.callId, message.tool, message.output)
            }
        }

    private fun toStored(part: AiPart): StoredPart? =
        when (part) {
            is AiPart.Reasoning -> null
            is AiPart.Text -> StoredPart.Text(part.text)
            is AiPart.ToolCall -> StoredPart.ToolCall(part.id, part.name, part.arguments)
        }

    private fun fromStored(message: StoredMessage): AiMessage =
        when (message) {
            is StoredMessage.User -> AiMessage.User(message.text)
            is StoredMessage.Assistant -> AiMessage.Assistant(message.parts.map(::fromStored))
            is StoredMessage.ToolResult -> AiMessage.ToolResult(message.callId, message.tool, message.output)
        }

    private fun fromStored(part: StoredPart): AiPart =
        when (part) {
            is StoredPart.Text -> AiPart.Text(part.text)
            is StoredPart.ToolCall -> AiPart.ToolCall(part.id, part.name, part.arguments)
        }
}

@Serializable
private data class StoredChat(
    val version: Int,
    val messages: List<StoredMessage>,
)

@Serializable
private sealed interface StoredMessage {
    @Serializable
    @SerialName("user")
    data class User(
        val text: String,
    ) : StoredMessage

    @Serializable
    @SerialName("assistant")
    data class Assistant(
        val parts: List<StoredPart>,
    ) : StoredMessage

    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        val callId: String,
        val tool: String,
        val output: String,
    ) : StoredMessage
}

@Serializable
private sealed interface StoredPart {
    @Serializable
    @SerialName("text")
    data class Text(
        val text: String,
    ) : StoredPart

    @Serializable
    @SerialName("tool_call")
    data class ToolCall(
        val id: String,
        val name: String,
        val arguments: String,
    ) : StoredPart
}
