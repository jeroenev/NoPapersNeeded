package dev.npn.core.app.aiedit

import dev.npn.core.ai.AiEditRequest
import dev.npn.core.ai.AiEditSuggestion
import dev.npn.core.ai.AiRunBudget
import dev.npn.core.testing.FakeAiSuggest
import dev.npn.core.testing.edit
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** The per-run request cap: it stops dispatch exactly at the budget and reports what it skipped. */
class SuggestionRunnerCapTest {
    /** Ask [ai] about [docs] documents for tags under [budget], each answer handed to [then]. */
    private suspend fun ask(
        ai: FakeAiSuggest,
        docs: Int,
        budget: AiRunBudget? = null,
        then: suspend (index: Int, suggestion: AiEditSuggestion) -> AiEditSuggestion = { _, suggestion -> suggestion },
    ) = SuggestionRunner(ai).suggest(List(docs) { "d$it" }, AiEditRequest(tags = true), budget = budget, then = then)

    @Test
    fun theCapStopsTheRunAndLeavesTheRestUnasked() =
        runTest {
            val ai = FakeAiSuggest().apply { edit = edit() }
            val outcomes = ask(ai, 5, AiRunBudget(cap = 2))

            outcomes.outcomes.size shouldBe 2
            outcomes.capReached shouldBe true
            outcomes.skipped(5) shouldBe 3
            ai.suggestEditsCalls.size shouldBe 2
        }

    @Test
    fun noCapAsksEveryDocument() =
        runTest {
            val ai = FakeAiSuggest().apply { edit = edit() }
            val outcomes = ask(ai, 3)

            outcomes.outcomes.size shouldBe 3
            outcomes.capReached shouldBe false
            outcomes.skipped(3) shouldBe 0
        }

    @Test
    fun aBudgetSeededFromTheLedgerDoesNotAskAgain() =
        runTest {
            val ai = FakeAiSuggest().apply { edit = edit() }
            val outcomes = ask(ai, 2, AiRunBudget(cap = 2, initiallyUsed = 2))

            outcomes.outcomes.size shouldBe 0
            outcomes.capReached shouldBe true
            ai.suggestEditsCalls shouldBe emptyList()
        }

    @Test
    fun aCallThatFailedBeforeAnyResponseGivesItsSlotBack() =
        runTest {
            val ai =
                FakeAiSuggest().apply {
                    edit = edit()
                    failWith = { docId -> if (docId == "d0") error("429 Too Many Requests") }
                }
            val budget = AiRunBudget(cap = 2)
            val outcomes = ask(ai, 3, budget)

            // The failed call was not paid for, so the cap of two still buys two answers.
            outcomes.outcomes.count { it.outcome.isSuccess } shouldBe 2
            outcomes.capReached shouldBe false
            budget.usedRequests() shouldBe 2
        }

    @Test
    fun aFailureAfterTheAnswerArrivedKeepsItsSlot() =
        runTest {
            val ai = FakeAiSuggest().apply { edit = edit() }
            val budget = AiRunBudget(cap = 2)
            val outcomes =
                ask(ai, 3, budget) { index, suggestion -> if (index == 0) error("projection failed") else suggestion }

            // The answer was paid for even though what came after it failed.
            ai.suggestEditsCalls.size shouldBe 2
            outcomes.capReached shouldBe true
            budget.usedRequests() shouldBe 2
        }

    @Test
    fun aDocumentAnsweredWithoutARequestGivesItsSlotBack() =
        runTest {
            val ai =
                FakeAiSuggest().apply {
                    edit = edit()
                    notRequested = setOf("d0")
                }
            val budget = AiRunBudget(cap = 1)
            val outcomes = ask(ai, 2, budget)

            // Nothing was sent for d0, so the one paid request is still d1's.
            outcomes.outcomes.map { it.index } shouldBe listOf(0, 1)
            outcomes.capReached shouldBe false
            budget.usedRequests() shouldBe 1
        }

    @Test
    fun aCancelledCallKeepsItsSlotSoTheNextBatchIsRefusedRatherThanLeftWaiting() =
        runTest {
            val ai =
                FakeAiSuggest().apply {
                    edit = edit()
                    gate = CompletableDeferred()
                }
            val budget = AiRunBudget(cap = 1)
            val batch = launch { ask(ai, 1, budget) }
            runCurrent()
            batch.cancelAndJoin()

            // The cancelled call may have been paid: its slot stays spent, and settled.
            budget.usedRequests() shouldBe 1
            budget.tryAcquire() shouldBe false
        }
}
