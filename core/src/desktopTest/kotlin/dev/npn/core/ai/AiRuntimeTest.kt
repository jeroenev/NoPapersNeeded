package dev.npn.core.ai

import ai.koog.prompt.executor.clients.anthropic.AnthropicParams
import ai.koog.prompt.executor.clients.anthropic.models.AnthropicThinking
import ai.koog.prompt.executor.clients.google.GoogleParams
import ai.koog.prompt.executor.clients.openai.OpenAIChatParams
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import ai.koog.prompt.executor.ollama.client.OllamaParams
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.test.Test

class AiRuntimeTest {
    /** A typed server address reduced to the root a provider client appends its own paths to. */
    @Test
    fun normalizeBaseUrlKeepsOnlyTheServerRoot() {
        val cases =
            listOf(
                "strips a trailing slash" to ("https://api.openai.com/" to "https://api.openai.com"),
                "strips a trailing v1" to ("https://api.openai.com/v1" to "https://api.openai.com"),
                "strips v1 with a trailing slash" to ("https://api.openai.com/v1/" to "https://api.openai.com"),
                "leaves a plain host untouched" to ("http://localhost:11434" to "http://localhost:11434"),
                "trims whitespace" to ("  https://api.openai.com/v1  " to "https://api.openai.com"),
                "keeps a mid-path v1" to ("https://x/v1/proxy" to "https://x/v1/proxy"),
                "strips a full chat/completions endpoint" to
                    ("https://opencode.ai/zen/go/v1/chat/completions" to "https://opencode.ai/zen/go"),
                "strips chat/completions without v1" to
                    ("https://gateway.example/api/chat/completions/" to "https://gateway.example/api"),
                "keeps a gateway's path prefix" to ("https://opencode.ai/zen/go" to "https://opencode.ai/zen/go"),
            )
        for ((name, case) in cases) {
            withClue(
                name,
            ) { AiProviderClients.normalizeBaseUrl(case.first) shouldBe case.second }
        }
    }

    @Test
    fun defaultReasoningMapsToNoOverrideForEveryProviderButAnthropic() {
        AiProvider.entries.filter { it != AiProvider.ANTHROPIC }.forEach { provider ->
            AiRuntime.reasoningParams(provider, "some-model", AiReasoningLevel.DEFAULT, toolLoop = false) shouldBe null
            AiRuntime.reasoningParams(provider, "some-model", AiReasoningLevel.DEFAULT, toolLoop = true) shouldBe null
        }
    }

    @Test
    fun openAiFamilyMapsToReasoningEffort() {
        listOf(AiProvider.OPENAI, AiProvider.CUSTOM, AiProvider.OPENCODE_GO).forEach { provider ->
            val params = AiRuntime.reasoningParams(provider, "some-model", AiReasoningLevel.LOW, toolLoop = true)
            params.shouldBeInstanceOf<OpenAIChatParams>().reasoningEffort shouldBe ReasoningEffort.LOW
            val none = AiRuntime.reasoningParams(provider, "some-model", AiReasoningLevel.NONE, toolLoop = false)
            none.shouldBeInstanceOf<OpenAIChatParams>().reasoningEffort shouldBe ReasoningEffort.NONE
        }
    }

    @Test
    fun budgetThinkingClaudeIdsAreRecognised() {
        listOf(
            "claude-3-7-sonnet-latest",
            "claude-sonnet-4-5",
            "claude-sonnet-4-5-20250929",
            "claude-haiku-4-5",
            "claude-opus-4-1",
            "claude-opus-4-0",
            "claude-opus-4-20250514",
        ).forEach { AiProviderClients.isBudgetThinkingClaude(it) shouldBe true }
        listOf(
            "claude-opus-4-6",
            "claude-opus-4-8",
            "claude-sonnet-5-5",
            "claude-opus-5",
            "claude-haiku-5-5",
            "some-model",
        ).forEach { AiProviderClients.isBudgetThinkingClaude(it) shouldBe false }
    }

    @Test
    fun currentClaudeGetsAdaptiveThinkingAndEffortNeverABudgetOrDisabled() {
        // Current Claude models reject budget_tokens, and the newest reject thinking: disabled.
        AiReasoningLevel.entries.forEach { level ->
            listOf(true, false).forEach { toolLoop ->
                val params =
                    AiRuntime
                        .reasoningParams(AiProvider.ANTHROPIC, "claude-opus-5-5", level, toolLoop)
                        .shouldBeInstanceOf<AnthropicParams>()
                params.thinking shouldBe null
                params.maxTokens shouldBe 16_000
            }
        }
        val high = AiRuntime.reasoningParams(AiProvider.ANTHROPIC, "claude-opus-5-5", AiReasoningLevel.HIGH, false)
        high.shouldBeInstanceOf<AnthropicParams>().additionalProperties.toString() shouldBe
            """{thinking={"type":"adaptive"}, output_config={"effort":"high"}}"""
        val none = AiRuntime.reasoningParams(AiProvider.ANTHROPIC, "claude-opus-5-5", AiReasoningLevel.NONE, true)
        none.shouldBeInstanceOf<AnthropicParams>().additionalProperties.toString() shouldBe
            """{output_config={"effort":"low"}}"""
        val ocr = AiRuntime.ocrParams(anthropicConfig("claude-sonnet-5-5")).shouldBeInstanceOf<AnthropicParams>()
        ocr.thinking shouldBe null
        ocr.maxTokens shouldBe 16_000
    }

    @Test
    fun budgetThinkingClaudeKeepsItsBudgetOutsideTheToolLoop() {
        val params =
            AiRuntime.reasoningParams(AiProvider.ANTHROPIC, "claude-haiku-4-5", AiReasoningLevel.HIGH, toolLoop = false)
        val anthropic = params.shouldBeInstanceOf<AnthropicParams>()
        anthropic.thinking.shouldBeInstanceOf<AnthropicThinking.Enabled>().budgetTokens shouldBe 16_384
        anthropic.maxTokens shouldBe 16_384 + 4_096
        AiRuntime.reasoningParams(
            AiProvider.ANTHROPIC,
            "claude-haiku-4-5",
            AiReasoningLevel.MEDIUM,
            toolLoop = true,
        ) shouldBe
            null
        AiRuntime.reasoningParams(
            AiProvider.ANTHROPIC,
            "claude-haiku-4-5",
            AiReasoningLevel.DEFAULT,
            toolLoop = true,
        ) shouldBe
            null
        val none =
            AiRuntime.reasoningParams(
                AiProvider.ANTHROPIC,
                "claude-haiku-4-5",
                AiReasoningLevel.NONE,
                toolLoop = true,
            )
        none.shouldBeInstanceOf<AnthropicParams>().thinking.shouldBeInstanceOf<AnthropicThinking.Disabled>()
        val ocr = AiRuntime.ocrParams(anthropicConfig("claude-haiku-4-5")).shouldBeInstanceOf<AnthropicParams>()
        ocr.thinking.shouldBeInstanceOf<AnthropicThinking.Disabled>()
        ocr.maxTokens shouldBe 4_096
    }

    private fun anthropicConfig(model: String) =
        AiConfig(enabled = true, provider = AiProvider.ANTHROPIC, apiKey = "unused", model = model)

    @Test
    fun googleMapsToThinkingBudget() {
        val medium =
            AiRuntime.reasoningParams(
                AiProvider.GOOGLE,
                "some-model",
                AiReasoningLevel.MEDIUM,
                toolLoop = true,
            )
        medium.shouldBeInstanceOf<GoogleParams>().thinkingConfig?.thinkingBudget shouldBe 8_192
        val none = AiRuntime.reasoningParams(AiProvider.GOOGLE, "some-model", AiReasoningLevel.NONE, toolLoop = false)
        none.shouldBeInstanceOf<GoogleParams>().thinkingConfig?.thinkingBudget shouldBe 0
    }

    @Test
    fun ollamaMapsToThinkFlag() {
        AiRuntime
            .reasoningParams(AiProvider.OLLAMA, "some-model", AiReasoningLevel.NONE, toolLoop = false)
            .shouldBeInstanceOf<OllamaParams>()
            .think shouldBe false
        AiRuntime
            .reasoningParams(AiProvider.OLLAMA, "some-model", AiReasoningLevel.HIGH, toolLoop = true)
            .shouldBeInstanceOf<OllamaParams>()
            .think shouldBe true
    }

    /**
     * LOW is the AI edits' default, and Ollama refuses `think: true` for a model that cannot think:
     * the default must leave the flag unset, or every edit call fails on most local models.
     */
    @Test
    fun ollamaLeavesThinkingUnsetAtTheDefaultEditLevel() {
        AiConfig().reasoningEdit shouldBe AiReasoningLevel.LOW
        AiRuntime.reasoningParams(AiProvider.OLLAMA, "llama3.2", AiReasoningLevel.LOW, toolLoop = false) shouldBe null
    }

    @Test
    fun providersWithoutReasoningKnobIgnoreTheLevel() {
        listOf(AiProvider.OPENROUTER, AiProvider.DEEPSEEK, AiProvider.MISTRAL).forEach { provider ->
            AiRuntime.reasoningParams(provider, "some-model", AiReasoningLevel.HIGH, toolLoop = false) shouldBe null
        }
    }

    @Test
    fun buildWiresEveryProviderToItsOwnKoogClient() {
        AiProvider.entries.forEach { provider ->
            val runtime =
                AiRuntime.build(
                    AiConfig(
                        enabled = true,
                        provider = provider,
                        model = "some-model",
                        apiKey = "key",
                        baseUrl = if (provider == AiProvider.CUSTOM) "http://localhost:1" else "",
                    ),
                )
            try {
                runtime.model.id shouldBe "some-model"
                runtime.model.provider.id shouldBe
                    when (provider) {
                        AiProvider.OPENAI, AiProvider.CUSTOM, AiProvider.OPENCODE_GO -> "openai"
                        AiProvider.ANTHROPIC -> "anthropic"
                        AiProvider.GOOGLE -> "google"
                        AiProvider.MISTRAL -> "mistralai"
                        AiProvider.DEEPSEEK -> "deepseek"
                        AiProvider.OPENROUTER -> "openrouter"
                        AiProvider.OLLAMA -> "ollama"
                    }
            } finally {
                runtime.close()
            }
        }
    }
}
