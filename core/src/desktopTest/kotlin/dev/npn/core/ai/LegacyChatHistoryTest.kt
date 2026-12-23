package dev.npn.core.ai

import dev.npn.core.db.KeyValueEntity
import dev.npn.core.db.TempIndexDb
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * What builds up to 0.2.1 stored under `ai-chat:<id>`: a list of Koog's own message type, written by
 * Koog's serializer. The fixture in `ai-chat-history/koog.json` is that serializer's output, made
 * while the app still used Koog (the test that made it is in commit 60689d27's version of this
 * file), and holds every message and part the chat agent could store. Koog's `prompt-model` sources
 * are the same in 1.1.1, 1.3.0 and 1.4.0, every version the app was built with. Never edit it.
 */
class LegacyChatHistoryTest {
    private val temp = TempIndexDb("npn-legacy-chat-test")
    private val chats = temp.deviceDb.keyValueDao()
    private val stored = checkNotNull(javaClass.getResource("/ai-chat-history/koog.json")).readText().trimEnd()

    @AfterTest
    fun teardown() = temp.close()

    @Test
    fun aStoredConversationKeepsEveryQuestionAnswerAndToolCall() {
        ChatHistoryCodec.decode(stored) shouldContainExactly
            listOf(
                AiMessage.User("Which \"tax\" letters came in 2026?\nAnd from whom?"),
                AiMessage.Assistant(
                    listOf(
                        AiPart.Text("Let me search."),
                        AiPart.ToolCall("call_a", "search_documents", """{"query":"tax","reviewed":true}"""),
                        AiPart.ToolCall("call_b", "list_tags", "{}"),
                    ),
                ),
                AiMessage.ToolResult("call_a", "search_documents", "- [doc:abc] file=\"tax.pdf\""),
                AiMessage.ToolResult("call_b", "list_tags", "- belasting (3 docs) €"),
                AiMessage.Assistant("One letter: [doc:abc]."),
                AiMessage.User("Thanks"),
            )
    }

    @Test
    fun aStoredConversationShowsInTheTranscriptAndIsConvertedByItsNextStoreOnly() =
        runTest {
            val key = "${ChatHistoryStore.KEY_PREFIX}old"
            chats.put(KeyValueEntity(key, stored))
            val history = ChatHistoryStore(chats)

            history.transcript("old") shouldContainExactly
                listOf(
                    AiChatHistoryItem.UserTurn("Which \"tax\" letters came in 2026?\nAnd from whom?"),
                    AiChatHistoryItem.AssistantTurn("Let me search."),
                    AiChatHistoryItem.ToolUse(
                        "search_documents",
                        mapOf("query" to "tax", "reviewed" to "true"),
                        "- [doc:abc] file=\"tax.pdf\"",
                    ),
                    AiChatHistoryItem.ToolUse("list_tags", emptyMap(), "- belasting (3 docs) €"),
                    AiChatHistoryItem.AssistantTurn("One letter: [doc:abc]."),
                    AiChatHistoryItem.UserTurn("Thanks"),
                )
            chats.get(key) shouldBe stored

            val messages = history.load("old")
            history.store("old", messages)

            chats.get(key) shouldBe ChatHistoryCodec.encode(messages)
            history.load("old") shouldContainExactly messages
        }

    @Test
    fun aMessageOrPartOfAnUnknownTypeIsRefused() {
        listOf(
            stored.replaceFirst("Message.Assistant", "Message.Developer"),
            stored.replaceFirst("MessagePart.Reasoning", "MessagePart.Attachment"),
        ).forEach { assertFailsWith<SerializationException> { ChatHistoryCodec.decode(it) } }
    }
}
