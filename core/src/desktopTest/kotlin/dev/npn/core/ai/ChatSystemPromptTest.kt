package dev.npn.core.ai

import dev.npn.core.db.TempIndexDb
import dev.npn.core.model.FieldKeys
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test

/** What system prompt a chat turn is asked under, whatever the conversation began with. */
class ChatSystemPromptTest {
    private val temp = TempIndexDb("npn-chat-system-prompt")
    private val db = temp.db

    @AfterTest
    fun teardown() = temp.close()

    /**
     * The system prompt carries the field registry, the language and today's date, all of which
     * can change between two questions; a later turn must be asked under the current one, not the
     * one the conversation began with.
     */
    @Test
    fun eachTurnIsAskedUnderTheCurrentSystemPrompt() =
        runTest {
            val earlier =
                listOf(
                    AiMessage.User("question 1"),
                    AiMessage.Assistant("answer 1"),
                )
            ChatHistoryStore(db.keyValueDao()).store("session-1", earlier)
            val client = ScriptedClient.answering(AiMessage.Assistant("answer 2"))

            ChatAgent(
                client,
                ChatHistoryStore(db.keyValueDao()),
                LibraryAiTools.toolsFor(db, FieldKeys.seedDefinitions()),
                AiRequest.NO_PARAMS,
                "system v2",
                15,
            ).run("question 2", "session-1").collect()

            client.requests.single().system shouldBe "system v2"
        }
}
