package dev.npn.core.ai

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test

/**
 * The chat memory and each request replay a conversation by its size in characters, cut between
 * whole turns, with old tool results stubbed. A turn here is a question, a tool call and its
 * result, and an answer.
 */
class ChatHistoryWindowTest {
    @Test
    fun aConversationThatFitsIsReplayedAsItIs() {
        val conversation = turn(1, result = "short") + turn(2, result = "short")

        ChatHistoryWindow.window(conversation, maxChars = 10_000, fullToolResultTurns = 2) shouldBe conversation
    }

    @Test
    fun theOldestWholeTurnsGoOnceTheBudgetIsSpent() {
        val conversation = turn(1) + turn(2) + turn(3)
        val turnChars = TURN_FIXED_CHARS + RESULT_CHARS

        val window = ChatHistoryWindow.window(conversation, maxChars = 2 * turnChars, fullToolResultTurns = 3)

        questions(window) shouldContainExactly listOf("question 2", "question 3")
        // Cut between turns: every result still follows the call it answers.
        window.first() shouldBe question(2)
    }

    @Test
    fun theNewestTurnIsKeptHoweverLong() {
        val conversation = turn(1) + turn(2, result = "x".repeat(50_000))

        val window = ChatHistoryWindow.window(conversation, maxChars = 1_000, fullToolResultTurns = 1)

        questions(window) shouldContainExactly listOf("question 2")
        results(window).single().output.length shouldBe 50_000
    }

    @Test
    fun toolResultsOlderThanTheLastTurnsAreStubbed() {
        val conversation = turn(1) + turn(2) + turn(3, result = "ok")

        val window = ChatHistoryWindow.window(conversation, maxChars = 100_000, fullToolResultTurns = 2)

        val (first, second, third) = results(window)
        first.output shouldContain "Earlier search_documents result omitted"
        // The stub keeps the call's id and tool, so the call it answers still pairs up with it.
        first.callId shouldBe "call-1"
        first.tool shouldBe "search_documents"
        second.output shouldBe "r".repeat(RESULT_CHARS)
        third.output shouldBe "ok"
        // Everything but the results is replayed as it was.
        questions(window) shouldContainExactly listOf("question 1", "question 2", "question 3")
        window.filterIsInstance<AiMessage.Assistant>().map { it.text } shouldContainExactly
            listOf("", "answer 1", "", "answer 2", "", "answer 3")
    }

    @Test
    fun theBudgetCountsAStubbedResultAtTheSizeOfItsStub() {
        // Turn 1's result alone is over the budget, but only its stub is replayed.
        val conversation = turn(1, result = "x".repeat(50_000)) + turn(2, result = "ok")

        val window = ChatHistoryWindow.window(conversation, maxChars = 1_000, fullToolResultTurns = 1)

        questions(window) shouldContainExactly listOf("question 1", "question 2")
    }

    @Test
    fun aShortResultIsKeptRatherThanStubbed() {
        val conversation = turn(1, result = "No documents match.") + turn(2)

        val window = ChatHistoryWindow.window(conversation, maxChars = 100_000, fullToolResultTurns = 1)

        results(window).first().output shouldBe "No documents match."
    }

    @Test
    fun theTailOfATurnAnOlderWindowCutIsDropped() {
        // A history stored by a count-based window can open mid-turn: a result whose call is gone.
        val cut = turn(1).drop(2)
        val conversation = cut + turn(2)

        val window = ChatHistoryWindow.window(conversation, maxChars = 100_000, fullToolResultTurns = 2)

        window shouldBe turn(2)
    }

    @Test
    fun theMemoryKeepsEveryToolResultInFull() {
        val conversation = List(5) { turn(it + 1) }.flatten()

        ChatHistoryWindow.memory(conversation) shouldBe conversation
    }

    @Test
    fun aRequestReplaysOnlyTheLatestToolResultsInFull() {
        val conversation = List(4) { turn(it + 1) }.flatten() + question(5)

        val window = ChatHistoryWindow.forRequest(conversation)

        // The question being answered and the turn before it.
        results(window).map { it.output == "r".repeat(RESULT_CHARS) } shouldContainExactly
            listOf(false, false, false, true)
    }

    @Test
    fun aGrowingTurnKeepsTheEarlierTurnsItStartedWith() {
        // Signed reasoning is bound to every message before it: an earlier turn dropped mid-loop
        // would invalidate the reasoning of the turn being answered.
        val start = turn(1) + question(2)
        val turns = ChatHistoryWindow.turnsForRequest(start)
        val grown = start + turn(2, result = "x".repeat(ChatHistoryWindow.REQUEST_CHARS)).drop(1)

        ChatHistoryWindow.turnsForRequest(grown) shouldBe 1
        questions(ChatHistoryWindow.forRequest(grown, turns)) shouldContainExactly listOf("question 1", "question 2")
    }

    @Test
    fun onlyTheTurnBeingAnsweredReplaysItsReasoning() {
        val conversation = withReasoning(turn(1)) + withReasoning(turn(2))

        val window = ChatHistoryWindow.forRequest(conversation, turns = 2)

        val reasoningByTurn =
            window.filterIsInstance<AiMessage.Assistant>().map { m -> m.parts.any { it is AiPart.Reasoning } }
        reasoningByTurn shouldContainExactly listOf(false, false, true, false)
    }

    @Test
    fun anEarlierAnswerHoldingOnlyReasoningIsNotReplayedEmpty() {
        val reasoningOnly = AiMessage.Assistant(listOf(reasoning))
        val conversation = turn(1) + reasoningOnly + turn(2)

        val window = ChatHistoryWindow.forRequest(conversation, turns = 2)

        window.filterIsInstance<AiMessage.Assistant>().none { it.parts.isEmpty() } shouldBe true
        window.size shouldBe conversation.size - 1
    }

    private val reasoning = AiPart.Reasoning(JsonObject(emptyMap()))

    /** [turn] with a reasoning part before its tool call. */
    private fun withReasoning(turn: List<AiMessage>): List<AiMessage> {
        val call = turn[1] as AiMessage.Assistant
        return listOf(turn[0], AiMessage.Assistant(listOf(reasoning) + call.parts)) + turn.drop(2)
    }

    private fun question(n: Int) = AiMessage.User("question $n")

    /** Question [n], a `search_documents` call answered with [result], and the answer. */
    private fun turn(
        n: Int,
        result: String = "r".repeat(RESULT_CHARS),
    ): List<AiMessage> =
        listOf(
            question(n),
            AiMessage.Assistant(listOf(AiPart.ToolCall("call-$n", "search_documents", "{}"))),
            AiMessage.ToolResult("call-$n", "search_documents", result),
            AiMessage.Assistant("answer $n"),
        )

    private fun questions(messages: List<AiMessage>): List<String> =
        messages.filterIsInstance<AiMessage.User>().map { it.text }

    private fun results(messages: List<AiMessage>): List<AiMessage.ToolResult> =
        messages.filterIsInstance<AiMessage.ToolResult>()

    private companion object {
        const val RESULT_CHARS = 1_000

        /** "question n" + the call's tool name and args + "answer n". */
        const val TURN_FIXED_CHARS = 10 + 16 + 2 + 8
    }
}
