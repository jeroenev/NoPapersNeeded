package dev.npn.core.ai

import dev.npn.core.util.NpnJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * Reads the chats builds up to 0.2.1 stored: a list of the message type of Koog, the AI library
 * those builds used, whose class names are the `type`s below. Nothing writes this format any more;
 * the next turn of such a chat stores it as [ChatHistoryCodec]'s own. Read-only for good: a device
 * keeps its chats for as long as the app stays installed.
 *
 * Only what the app uses is declared, so the rest (timestamps, token counts, reasoning) is skipped.
 * A message or part of a type not named here fails the decode, attachments included, which the app
 * never stored.
 */
internal object LegacyChatHistory {
    fun decode(stored: JsonArray): List<AiMessage> =
        NpnJson.Persisted.decodeFromJsonElement<List<KoogMessage>>(stored).flatMap(::toMessages)

    private fun toMessages(message: KoogMessage): List<AiMessage> =
        when (message) {
            is KoogMessage.System -> {
                emptyList()
            }

            is KoogMessage.User -> {
                val results = message.parts.filterIsInstance<KoogPart.ToolResult>().filter { it.tool.isNotBlank() }
                val texts = message.parts.filterIsInstance<KoogPart.Text>().map { it.text }
                results.map { AiMessage.ToolResult(it.id.orEmpty(), it.tool, it.output) } +
                    listOfNotNull(texts.ifEmpty { null }?.let { AiMessage.User(it.joinToString("")) })
            }

            is KoogMessage.Assistant -> {
                val parts = message.parts.mapNotNull(::toPart)
                if (parts.isEmpty()) emptyList() else listOf(AiMessage.Assistant(parts))
            }
        }

    private fun toPart(part: KoogPart): AiPart? =
        when (part) {
            is KoogPart.Text -> {
                AiPart.Text(part.text)
            }

            // Early builds stored a gateway's malformed frames, as calls (and results) with a blank name.
            is KoogPart.ToolCall -> {
                AiPart.ToolCall(part.id.orEmpty(), part.tool, part.args).takeIf { part.tool.isNotBlank() }
            }

            is KoogPart.Reasoning, is KoogPart.ToolResult -> {
                null
            }
        }
}

@Serializable
private sealed interface KoogMessage {
    @Serializable
    @SerialName("ai.koog.prompt.message.Message.System")
    data object System : KoogMessage

    @Serializable
    @SerialName("ai.koog.prompt.message.Message.User")
    data class User(
        val parts: List<KoogPart>,
    ) : KoogMessage

    @Serializable
    @SerialName("ai.koog.prompt.message.Message.Assistant")
    data class Assistant(
        val parts: List<KoogPart>,
    ) : KoogMessage
}

@Serializable
private sealed interface KoogPart {
    @Serializable
    @SerialName("ai.koog.prompt.message.MessagePart.Text")
    data class Text(
        val text: String,
    ) : KoogPart

    @Serializable
    @SerialName("ai.koog.prompt.message.MessagePart.Reasoning")
    data object Reasoning : KoogPart

    @Serializable
    @SerialName("ai.koog.prompt.message.MessagePart.Tool.Call")
    data class ToolCall(
        val id: String? = null,
        val tool: String,
        val args: String,
    ) : KoogPart

    @Serializable
    @SerialName("ai.koog.prompt.message.MessagePart.Tool.Result")
    data class ToolResult(
        val id: String? = null,
        val tool: String,
        val parts: List<KoogPart>,
    ) : KoogPart {
        val output: String get() = parts.filterIsInstance<Text>().joinToString("") { it.text }
    }
}
