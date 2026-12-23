package dev.npn.core.ai

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import dev.npn.core.db.KeyValueEntity
import dev.npn.core.db.TempIndexDb
import dev.npn.core.util.NpnJson
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * What builds up to 0.2.1 stored under `ai-chat:<id>`: a list of Koog's own message type, written by
 * Koog's serializer. The fixture in `ai-chat-history/koog.json` is that serializer's output, so
 * every reader of those chats is tested against the real bytes. Koog's `prompt-model` sources are the
 * same in 1.1.1, 1.3.0 and 1.4.0, every version the app was built with.
 */
class LegacyChatHistoryTest {
    private val temp = TempIndexDb("npn-legacy-chat-test")
    private val chats = temp.deviceDb.keyValueDao()
    private val stored = checkNotNull(javaClass.getResource("/ai-chat-history/koog.json")).readText().trimEnd()

    @AfterTest
    fun teardown() = temp.close()

    @Test
    fun theFixtureIsWhatKoogsSerializerWrites() {
        NpnJson.Persisted.encodeToString(ListSerializer(Message.serializer()), conversation) shouldBe stored
    }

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

    /** Every message and part the chat agent could store, with every optional field once set and once not. */
    private val conversation: List<Message> =
        listOf(
            Message.System("system prompt", request(0)),
            Message.User("Which \"tax\" letters came in 2026?\nAnd from whom?", request(1)),
            Message.Assistant(
                parts =
                    listOf(
                        MessagePart.Reasoning(
                            content = listOf("The user wants tax letters."),
                            summary = listOf("Looking for tax letters"),
                            encrypted = "c2lnbmF0dXJl",
                            id = "rs_1",
                        ),
                        MessagePart.Reasoning(content = emptyList()),
                        MessagePart.Text("Let me search."),
                        MessagePart.Tool.Call("call_a", "search_documents", """{"query":"tax","reviewed":true}"""),
                        MessagePart.Tool.Call("call_b", "list_tags", "{}"),
                        // A gateway's malformed frame, which builds before the blank-name check stored.
                        MessagePart.Tool.Call("call_c", "", "{}"),
                    ),
                metaInfo =
                    ResponseMetaInfo(
                        timestamp = at(2),
                        totalTokensCount = 120,
                        inputTokensCount = 100,
                        outputTokensCount = 20,
                        modelId = "claude-opus-5-5",
                        metadata = buildJsonObject { put("cacheReadInputTokens", 7) },
                    ),
                finishReason = "tool_use",
            ),
            result("call_a", "search_documents", "- [doc:abc] file=\"tax.pdf\""),
            result("call_b", "list_tags", "- belasting (3 docs) €"),
            result("call_c", "", "Error: unknown tool \"\"."),
            Message.Assistant("One letter: [doc:abc].", ResponseMetaInfo(at(4))),
            Message.User("Thanks", request(5)),
            Message.Assistant(emptyList<MessagePart.ResponsePart>(), ResponseMetaInfo.Empty),
        )

    private fun result(
        id: String,
        tool: String,
        output: String,
    ) = Message.User(MessagePart.Tool.Result(id, tool, output), request(3))

    private fun request(second: Int) = RequestMetaInfo(at(second))

    private fun at(second: Int): Instant = Instant.parse("2026-12-01T10:00:00Z").plus(second.seconds)
}
