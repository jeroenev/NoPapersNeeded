package dev.npn.core.ai

import dev.npn.core.db.KeyValueEntity
import dev.npn.core.db.TempIndexDb
import dev.npn.core.model.FieldKeys
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFails

/** Unreadable device-local conversations must survive a read or an attempted new turn. */
class ChatStorageFailureTest {
    private val temp = TempIndexDb("npn-chat-storage-failure-test")
    private val chats = temp.deviceDb.keyValueDao()

    @AfterTest
    fun teardown() = temp.close()

    @Test
    fun anUnreadableSessionListCannotBeReplacedByANewQuestion() =
        runTest {
            val key = "${ChatHistoryStore.KEY_PREFIX}session-metadata"
            val stored = """[{"id":"saved","title":{},"updatedAt":1}]"""
            chats.put(KeyValueEntity(key, stored))
            val facade = AiFacadeImpl(temp.db, chats) { AiConfig() }

            assertFails { facade.ask("new", "question").collect() }

            chats.get(key) shouldBe stored
            assertFails { facade.chatSessions() }
        }

    /**
     * One undecodable conversation behind a placeholder title is protected by its own reads; it
     * must not stop the list, or edits to every other session.
     */
    @Test
    fun anUnreadableConversationBehindAPlaceholderTitleLeavesTheOthersUsable() =
        runTest {
            ChatSessions(chats).save(
                listOf(AiChatSession("broken", "New chat", 2L), AiChatSession("ok", "Something", 1L)),
            )
            val brokenKey = "${ChatHistoryStore.KEY_PREFIX}broken"
            val stored = """[{"type":"future-message","content":"saved conversation"}]"""
            chats.put(KeyValueEntity(brokenKey, stored))
            ChatHistoryStore(chats).store("ok", listOf(AiMessage.Assistant("answer")))
            val facade = AiFacadeImpl(temp.db, chats) { AiConfig() }

            facade.chatSessions().map { it.id } shouldContainExactly listOf("broken", "ok")
            facade.clearChatSession("ok")
            facade.deleteChatSession("ok")

            facade.chatSessions().map { it.id } shouldContainExactly listOf("broken")
            chats.get(brokenKey) shouldBe stored
        }

    @Test
    fun anUnreadableTranscriptCannotBeReplacedByANewAnswer() =
        runTest {
            val key = "${ChatHistoryStore.KEY_PREFIX}saved"
            // A message type from a build this one cannot decode is still user content.
            val stored = """[{"type":"future-message","content":"saved conversation"}]"""
            chats.put(KeyValueEntity(key, stored))
            val history = ChatHistoryStore(chats)
            val agent =
                ChatAgent(
                    ScriptedClient.answering(AiMessage.Assistant("answer")),
                    history,
                    LibraryAiTools.toolsFor(temp.db, FieldKeys.seedDefinitions()),
                    AiRequest.NO_PARAMS,
                    "system",
                    15,
                )

            assertFails { history.load("saved") }
            assertFails { agent.run("next question", "saved").collect() }

            chats.get(key) shouldBe stored
        }
}
