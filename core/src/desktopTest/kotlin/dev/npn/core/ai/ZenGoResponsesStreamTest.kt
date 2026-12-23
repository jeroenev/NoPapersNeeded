package dev.npn.core.ai

import dev.npn.core.util.runCatchingCancellable
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * The OpenCode Go gateway serves OpenAI-family models on the Responses API and everything else on
 * chat/completions, and answers HTTP 500 when asked on the wrong one. These tests pin both halves
 * of that: which endpoint a config is routed to, and that the gateway's non-standard trailing
 * `event: ping` frame does not destroy an otherwise complete turn.
 *
 * The gateway is a local [FakeSseGateway] replaying a captured stream, so this runs offline with
 * no API key.
 */
class ZenGoResponsesStreamTest {
    @Test
    fun openAiFamilyModelsOnOpenCodeGoUseTheResponsesApi() {
        listOf(
            "gpt-5.6-luna",
            "gpt-4o-mini",
            "GPT-5.1",
            "o3-mini",
            "o1",
            "gpt-5.1-codex-max",
            "openai/gpt-5",
        ).forEach { model ->
            usesResponsesApi(AiProvider.OPENCODE_GO, model) shouldBe true
        }
    }

    @Test
    fun otherModelsOnOpenCodeGoStayOnChatCompletions() {
        listOf(
            "kimi-k2.6",
            "glm-5.1",
            "deepseek-v4-pro",
            "qwen3.8-flash",
            "minimax-m3",
            "hy3",
            "grok-4.5",
            "",
        ).forEach { model ->
            usesResponsesApi(AiProvider.OPENCODE_GO, model) shouldBe false
        }
    }

    @Test
    fun otherProvidersKeepChatCompletionsEvenForOpenAiModelIds() {
        // Only the OpenCode Go gateway splits its models across the two APIs. api.openai.com serves
        // both, and a self-hosted OpenAI-compatible server named "gpt-..." serves only completions.
        listOf(AiProvider.OPENAI, AiProvider.CUSTOM).forEach { provider ->
            usesResponsesApi(provider, "gpt-5.6-luna") shouldBe false
        }
    }

    /** Whether [model] on [provider] is spoken to on the Responses API instead of chat/completions. */
    private fun usesResponsesApi(
        provider: AiProvider,
        model: String,
    ): Boolean =
        AiRuntime.build(AiConfig(enabled = true, provider = provider, apiKey = "unused", model = model)).use {
            it.client is ResponsesClient
        }

    private fun zenGoConfig(model: String) =
        AiConfig(enabled = true, provider = AiProvider.OPENCODE_GO, apiKey = "unused", model = model)

    /** One turn against the real gateway URL, sent to [gateway] instead. */
    private suspend fun streamOneTurn(
        model: String,
        gateway: FakeSseGateway,
    ): Result<List<AiStreamEvent>> {
        val transport = gateway.redirectingTransport()
        val runtime = AiRuntime.build(zenGoConfig(model), transport)
        val frames = mutableListOf<AiStreamEvent>()
        val outcome =
            runCatchingCancellable {
                runtime.client.stream(AiRequest("system", listOf(AiMessage.User("hi")))).collect { frames += it }
                frames.toList()
            }
        runtime.close()
        transport.close()
        return outcome
    }

    @Test
    fun eachModelIsCalledOnTheApiTheGatewayServesItOn() =
        runTest {
            val cases = listOf("gpt-5.6-luna" to "/zen/go/v1/responses", "kimi-k2.6" to "/zen/go/v1/chat/completions")
            for ((model, path) in cases) {
                FakeSseGateway.serving { gateway ->
                    streamOneTurn(model, gateway)
                    withClue(model) { gateway.requestedPaths shouldContainExactly listOf(path) }
                }
            }
        }

    @Test
    fun trailingPingFrameDoesNotDiscardTheCompletedTurn() =
        runTest {
            val frames = FakeSseGateway.serving { streamOneTurn("gpt-5.6-luna", it).getOrThrow() }

            frames.filterIsInstance<AiStreamEvent.TextDelta>().joinToString("") { it.text } shouldBe "Hi there friend!"
            val reply = frames.last().shouldBeInstanceOf<AiStreamEvent.Completed>().reply
            reply.message shouldBe AiMessage.Assistant("Hi there friend!")
        }

    @Test
    fun aTruncatedStreamStillFails() =
        runTest {
            // Same stream cut off before `response.completed`: the trailer must not pass for its end.
            val truncated =
                FakeSseGateway.zenGoResponsesStream().substringBefore("event: response.completed") +
                    "event: ping\ndata: {\"type\":\"ping\"}\n"
            FakeSseGateway.serving(truncated) { streamOneTurn("gpt-5.6-luna", it) }.isFailure shouldBe true
        }

    @Test
    fun anAnswerTheEndpointCutShortFailsWithItsReason() =
        runTest {
            val cut =
                FakeSseGateway.zenGoResponsesStream().substringBefore("event: response.completed") +
                    "event: response.incomplete\ndata: {\"type\":\"response.incomplete\",\"response\":" +
                    "{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n\n"
            FakeSseGateway
                .serving(cut) { streamOneTurn("gpt-5.6-luna", it) }
                .exceptionOrNull()
                ?.message shouldBe "The answer was cut short: max_output_tokens"
        }
}
