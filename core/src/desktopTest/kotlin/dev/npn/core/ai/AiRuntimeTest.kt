package dev.npn.core.ai

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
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

    /** The request fields a level becomes; `{}` leaves the endpoint's own behaviour. */
    private fun params(
        provider: AiProvider,
        level: AiReasoningLevel,
        model: String = "some-model",
        toolLoop: Boolean = false,
    ): String = AiRuntime.reasoningParams(provider, model, level, toolLoop).toString()

    @Test
    fun defaultReasoningMapsToNoOverrideForEveryProviderButAnthropic() {
        AiProvider.entries.filter { it != AiProvider.ANTHROPIC }.forEach { provider ->
            params(provider, AiReasoningLevel.DEFAULT, toolLoop = false) shouldBe "{}"
            params(provider, AiReasoningLevel.DEFAULT, toolLoop = true) shouldBe "{}"
        }
    }

    @Test
    fun providersWithoutAMappedReasoningSettingIgnoreTheLevel() {
        listOf(AiProvider.MISTRAL, AiProvider.DEEPSEEK, AiProvider.OPENROUTER).forEach { provider ->
            AiReasoningLevel.entries.forEach { level -> params(provider, level) shouldBe "{}" }
        }
    }

    @Test
    fun openAiCompatibleEndpointsGetAnEffortLabel() {
        val labels =
            mapOf(
                AiReasoningLevel.NONE to "none",
                AiReasoningLevel.LOW to "low",
                AiReasoningLevel.MEDIUM to "medium",
                AiReasoningLevel.HIGH to "high",
            )
        for ((level, label) in labels) {
            for (toolLoop in listOf(true, false)) {
                val field = """{"reasoning_effort":"$label"}"""
                params(AiProvider.OPENAI, level, "gpt-5.6-luna", toolLoop) shouldBe field
                params(AiProvider.CUSTOM, level, "gpt-5.6-luna", toolLoop) shouldBe field
                params(AiProvider.OPENCODE_GO, level, "kimi-k2.6", toolLoop) shouldBe field
                // Those models are served on the Responses API, which spells it another way.
                params(AiProvider.OPENCODE_GO, level, "gpt-5.6-luna", toolLoop) shouldBe
                    """{"reasoning":{"effort":"$label"}}"""
            }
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
        val expected =
            mapOf(
                AiReasoningLevel.DEFAULT to """{"max_tokens":16000}""",
                AiReasoningLevel.NONE to """{"max_tokens":16000,"output_config":{"effort":"low"}}""",
                AiReasoningLevel.LOW to adaptive("low"),
                AiReasoningLevel.MEDIUM to adaptive("medium"),
                AiReasoningLevel.HIGH to adaptive("high"),
            )
        for ((level, fields) in expected) {
            for (toolLoop in listOf(true, false)) {
                params(AiProvider.ANTHROPIC, level, "claude-opus-5-5", toolLoop) shouldBe fields
            }
        }
        AiRuntime.ocrParams(anthropicConfig("claude-sonnet-5-5")).toString() shouldBe
            """{"max_tokens":16000,"output_config":{"effort":"low"}}"""
    }

    private fun adaptive(effort: String) =
        """{"max_tokens":16000,"thinking":{"type":"adaptive"},"output_config":{"effort":"$effort"}}"""

    @Test
    fun budgetThinkingClaudeKeepsItsBudgetOutsideTheToolLoop() {
        val model = "claude-haiku-4-5"
        params(AiProvider.ANTHROPIC, AiReasoningLevel.HIGH, model, toolLoop = false) shouldBe
            """{"max_tokens":20480,"thinking":{"type":"enabled","budget_tokens":16384}}"""
        params(AiProvider.ANTHROPIC, AiReasoningLevel.MEDIUM, model, toolLoop = true) shouldBe "{}"
        params(AiProvider.ANTHROPIC, AiReasoningLevel.DEFAULT, model, toolLoop = true) shouldBe "{}"
        params(AiProvider.ANTHROPIC, AiReasoningLevel.NONE, model, toolLoop = true) shouldBe
            """{"thinking":{"type":"disabled"}}"""
        AiRuntime.ocrParams(anthropicConfig(model)).toString() shouldBe
            """{"max_tokens":4096,"thinking":{"type":"disabled"}}"""
    }

    private fun anthropicConfig(model: String) =
        AiConfig(enabled = true, provider = AiProvider.ANTHROPIC, apiKey = "unused", model = model)

    @Test
    fun googleMapsToThinkingBudget() {
        params(AiProvider.GOOGLE, AiReasoningLevel.MEDIUM, toolLoop = true) shouldBe
            """{"generationConfig":{"thinkingConfig":{"thinkingBudget":8192}}}"""
        params(AiProvider.GOOGLE, AiReasoningLevel.NONE) shouldBe
            """{"generationConfig":{"thinkingConfig":{"thinkingBudget":0}}}"""
    }

    @Test
    fun ollamaMapsToThinkFlag() {
        params(AiProvider.OLLAMA, AiReasoningLevel.NONE) shouldBe """{"think":false}"""
        params(AiProvider.OLLAMA, AiReasoningLevel.HIGH, toolLoop = true) shouldBe """{"think":true}"""
    }

    /**
     * LOW is the AI edits' default, and Ollama refuses `think: true` for a model that cannot think:
     * the default must leave the flag unset, or every edit call fails on most local models.
     */
    @Test
    fun ollamaLeavesThinkingUnsetAtTheDefaultEditLevel() {
        AiConfig().reasoningEdit shouldBe AiReasoningLevel.LOW
        params(AiProvider.OLLAMA, AiReasoningLevel.LOW, "llama3.2") shouldBe "{}"
    }
}
