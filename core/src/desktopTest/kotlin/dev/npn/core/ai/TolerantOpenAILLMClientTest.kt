package dev.npn.core.ai

import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlin.test.Test

class TolerantOpenAILLMClientTest {
    private fun client() =
        TolerantOpenAILLMClient(
            apiKey = "unused",
            settings = OpenAIClientSettings(baseUrl = "https://example.test"),
            httpClientFactory = KtorKoogHttpClient.Factory(),
        ).also { it.close() }

    /** A chunk that carries no choices decodes as an empty-choices response instead of throwing. */
    @Test
    fun dropsAChunkWithoutChoices() {
        val cases =
            listOf(
                // The exact malformed trailing chunk the opencode.ai/zen/go gateway appends: no
                // id/created/model/object, empty choices. Strict Koog decoding would throw
                // MissingFieldException.
                "the gateway's non-standard cost chunk" to
                    """{"choices":[],"x-opencode-type":"inference-cost","cost":"0.00008246"}""",
                "a trailing zero-cost chunk" to """{"choices":[],"cost":"0"}""",
                "a chunk with absent choices" to """{"cost":"0"}""",
                "a null error, which is no error" to """{"choices":[],"error":null}""",
            )
        for ((name, chunk) in cases) {
            withClue(
                name,
            ) { client().decodeStreamingResponseTolerant(chunk).choices.shouldBeEmpty() }
        }
    }

    /**
     * LiteLLM and vLLM end a stream that failed mid-way with an error chunk and no choices; it must
     * fail the turn with the server's text, not pass for an empty frame.
     */
    @Test
    fun anInBandErrorChunkFailsWithTheServersText() {
        val cases =
            listOf(
                """{"error":{"message":"upstream timed out","type":"server_error","code":504}}""" to
                    "upstream timed out",
                """{"error":"overloaded"}""" to "overloaded",
            )
        for ((chunk, message) in cases) {
            withClue(chunk) {
                shouldThrow<IllegalStateException> { client().decodeStreamingResponseTolerant(chunk) }.message shouldBe
                    message
            }
        }
    }

    @Test
    fun stillDecodesAWellFormedContentChunk() {
        // A normal delta chunk must decode as usual (non-empty choices with the text delta).
        val chunk =
            """
            {"id":"c1","created":1,"model":"m","object":"chat.completion.chunk",
             "choices":[{"index":0,"delta":{"content":"hi"}}]}
            """.trimIndent().replace("\n", "")
        val decoded = client().decodeStreamingResponseTolerant(chunk)
        decoded.choices shouldHaveSize 1
        decoded.choices
            .first()
            .delta.content shouldBe "hi"
    }
}
