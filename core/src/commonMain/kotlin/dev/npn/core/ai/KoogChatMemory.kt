package dev.npn.core.ai

import ai.koog.agents.chatMemory.feature.ChatHistoryProvider
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo

/** [store] as Koog's agent loads and stores a conversation: in Koog's own message types. */
internal class KoogChatMemory(
    private val store: ChatHistoryStore,
) : ChatHistoryProvider {
    override suspend fun store(
        conversationId: String,
        messages: List<Message>,
    ) = store.store(conversationId, messages.flatMap(::fromKoog))

    override suspend fun load(conversationId: String): List<Message> = store.load(conversationId).map(::toKoog)

    private fun fromKoog(message: Message): List<AiMessage> =
        when (message) {
            is Message.System -> {
                emptyList()
            }

            is Message.User -> {
                message.parts.mapNotNull { part ->
                    when (part) {
                        is MessagePart.Text -> AiMessage.User(part.text)
                        is MessagePart.Tool.Result -> AiMessage.ToolResult(part.id.orEmpty(), part.tool, part.output)
                        is MessagePart.Attachment -> null
                    }
                }
            }

            is Message.Assistant -> {
                listOf(AiMessage.Assistant(message.parts.mapNotNull(::fromKoog)))
            }
        }

    private fun fromKoog(part: MessagePart): AiPart? =
        when (part) {
            is MessagePart.Text -> AiPart.Text(part.text)
            is MessagePart.Tool.Call -> AiPart.ToolCall(part.id.orEmpty(), part.tool, part.args)
            else -> null
        }

    private fun toKoog(message: AiMessage): Message =
        when (message) {
            is AiMessage.User -> {
                Message.User(message.text, RequestMetaInfo.Empty)
            }

            is AiMessage.ToolResult -> {
                Message.User(
                    MessagePart.Tool.Result(message.callId, message.tool, message.output),
                    RequestMetaInfo.Empty,
                )
            }

            is AiMessage.Assistant -> {
                Message.Assistant(
                    message.parts.map { part ->
                        when (part) {
                            is AiPart.Text -> MessagePart.Text(part.text)
                            is AiPart.ToolCall -> MessagePart.Tool.Call(part.id, part.name, part.arguments)
                        }
                    },
                    ResponseMetaInfo.Empty,
                )
            }
        }
}
