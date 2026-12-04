package dev.npn.core.ai

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The page-transcription retry policy ([transcribeWithRetry]). This is the piece that decides how
 * many paid calls one unreadable page costs, so the count matters as much as the result.
 */
class AiOcrRetryTest {
    private var calls = 0

    /** One page over two attempts, whose calls answer [answers] in turn; a [Throwable] is that call's failure. */
    private suspend fun transcribe(vararg answers: Any?): String {
        calls = 0
        return transcribeWithRetry(attempts = 2) {
            when (val answer = answers[calls++]) {
                is Throwable -> throw answer
                else -> answer as String?
            }
        }
    }

    /** Each row: the calls' answers in turn (every one asked for, no more) and the page's text. */
    @Test
    fun aPageIsReadWithinItsAttempts() =
        runTest {
            val cases =
                listOf(
                    Triple("first usable answer stops the retry loop", listOf("Invoice 42"), "Invoice 42"),
                    // "" is the model reporting a page with no text (AiText.parseTranscription), not a
                    // failed call. Asking again would only buy the same answer at the same price.
                    Triple("an explicitly blank page is an answer and is not retried", listOf(""), ""),
                    Triple("an unusable answer is retried once and then accepted as no text", listOf(null, null), ""),
                    Triple(
                        "a retry that succeeds recovers the page",
                        listOf(null, "second time lucky"),
                        "second time lucky",
                    ),
                    Triple(
                        "a retry after a transient endpoint error recovers the page",
                        listOf(IllegalStateException("502 from the endpoint"), "read on the retry"),
                        "read on the retry",
                    ),
                )
            for ((name, answers, text) in cases) {
                withClue(name) {
                    transcribe(*answers.toTypedArray()) shouldBe text
                    calls shouldBe answers.size
                }
            }
        }

    @Test
    fun everyAttemptFailingRethrowsRatherThanReportingAnEmptyPage() =
        runTest {
            // A page whose text is unknown must fail its document's run. Returning "" here would
            // publish a write-once sidecar with a silent hole in it.
            val failure = IllegalStateException("no vision support on this model")
            assertFailsWith<IllegalStateException> { transcribe(failure, failure) }.message shouldBe failure.message
            calls shouldBe 2
        }

    @Test
    fun anErrorFollowedByAnUnusableAnswerStillFails() =
        runTest {
            // Mixed outcomes: something did go wrong, so the run hears about it rather than
            // recording the page as blank.
            assertFailsWith<IllegalStateException> { transcribe(IllegalStateException("connection reset"), null) }
            calls shouldBe 2
        }

    @Test
    fun cancellationLeavesImmediatelyInsteadOfSpendingAnotherCall() =
        runTest {
            // The caller is gone; a second call would be billed for a result nobody reads.
            assertFailsWith<CancellationException> { transcribe(CancellationException("session closed")) }
            calls shouldBe 1
        }
}
