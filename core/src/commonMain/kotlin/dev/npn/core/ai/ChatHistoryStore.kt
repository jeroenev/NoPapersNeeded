package dev.npn.core.ai

import dev.npn.core.db.KeyValueDao
import dev.npn.core.db.KeyValueEntity

/**
 * Device-local chat history, kept in [kv]: the library's device database, which an index rebuild
 * leaves alone, since a conversation is user content nothing could recreate. Writes go through
 * [ownWrite], so the session can wait them out before it closes the database.
 */
internal class ChatHistoryStore(
    private val kv: KeyValueDao,
    private val ownWrite: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    suspend fun store(
        conversationId: String,
        messages: List<AiMessage>,
    ) = ownWrite { kv.put(KeyValueEntity(key(conversationId), ChatHistoryCodec.encode(messages))) }

    /**
     * [conversationId]'s messages, none when it has nothing stored. Throws when what is stored
     * cannot be read: it is still user content, and reading it as empty would let the next turn
     * replace it, a newer build's history included.
     */
    suspend fun load(conversationId: String): List<AiMessage> =
        kv.get(key(conversationId))?.let(ChatHistoryCodec::decode).orEmpty()

    /** [conversationId]'s stored messages as the items the chat transcript renders. */
    suspend fun transcript(conversationId: String): List<AiChatHistoryItem> {
        val items = mutableListOf<AiChatHistoryItem>()
        val toolIndexes = mutableMapOf<String, Int>()

        load(conversationId).forEach { message ->
            when (message) {
                is AiMessage.User -> {
                    if (message.text.isNotBlank()) items += AiChatHistoryItem.UserTurn(message.text)
                }

                is AiMessage.Assistant -> {
                    message.text.takeIf { it.isNotBlank() }?.let { items += AiChatHistoryItem.AssistantTurn(it) }
                    message.toolCalls.forEach { call ->
                        toolIndexes[call.id] = items.size
                        items += AiChatHistoryItem.ToolUse(call.name, toolArgs(call.arguments), result = "")
                    }
                }

                is AiMessage.ToolResult -> {
                    toolIndexes[message.callId]?.let { index ->
                        val tool = items[index] as AiChatHistoryItem.ToolUse
                        items[index] = tool.copy(result = message.output)
                    }
                }
            }
        }

        return items
    }

    /** Whether [conversationId] has anything stored, without decoding it. */
    suspend fun has(conversationId: String): Boolean = kv.get(key(conversationId)) != null

    suspend fun delete(conversationId: String) = ownWrite { kv.delete(key(conversationId)) }

    private fun key(conversationId: String): String = "$KEY_PREFIX$conversationId"

    companion object {
        /** Every chat key starts with this, the session list's included ([ChatSessions]). */
        const val KEY_PREFIX = "ai-chat:"
    }
}
