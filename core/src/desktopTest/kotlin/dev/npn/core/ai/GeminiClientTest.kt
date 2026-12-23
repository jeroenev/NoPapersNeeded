package dev.npn.core.ai

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class GeminiClientTest {
    private suspend fun stream(vararg chunks: String): List<AiStreamEvent> {
        val config = AiConfig(enabled = true, provider = AiProvider.GOOGLE, apiKey = "k", model = "models/gemini-3-pro")
        return ScriptedEndpoint.streamed(config, chunks.joinToString("") { "data: $it\n\n" })
    }

    /** Gemini answers a request it will not serve with status 200 and no text. */
    @Test
    fun anAnswerThatWasBlockedFailsWithTheReason() =
        runTest {
            val cases =
                mapOf(
                    """{"promptFeedback":{"blockReason":"SAFETY"}}""" to "The prompt was blocked: SAFETY",
                    """{"candidates":[{"finishReason":"RECITATION"}]}""" to "No answer was given: RECITATION",
                    """{"candidates":[{"finishReason":"MALFORMED_FUNCTION_CALL","finishMessage":"Bad call"}]}""" to
                        "No answer was given: Bad call",
                )
            for ((chunk, message) in cases) {
                withClue(chunk) { shouldThrow<AiEndpointException> { stream(chunk) }.message shouldBe message }
            }
        }

    /** A summary of the thinking is not the answer, but the thinking is billed as output. */
    @Test
    fun thoughtsAreCountedButNotShown() =
        runTest {
            val events =
                stream(
                    """{"candidates":[{"content":{"parts":[{"text":"Hm","thought":true},{"text":"hi"}]}}]}""",
                    """{"candidates":[{"finishReason":"STOP"}],"usageMetadata":""" +
                        """{"promptTokenCount":5,"candidatesTokenCount":2,"thoughtsTokenCount":40}}""",
                )

            (events.last() as AiStreamEvent.Completed).reply shouldBe
                AiReply(AiMessage.Assistant("hi"), AiTokenUsage(input = 5, output = 42))
        }
}
