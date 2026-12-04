package dev.npn.core.ai

import dev.npn.core.settings.SettingsSnapshot
import dev.npn.core.settings.toAiConfig
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlin.test.Test

class AiConfigTest {
    @Test
    fun configuredOnlyWithEverythingItsProviderNeeds() {
        fun configured(
            name: String,
            config: AiConfig,
            expected: Boolean,
        ) = withClue(name) { config.configured shouldBe expected }

        configured("disabled", custom(enabled = false), false)
        configured("custom lacks a base URL", custom(baseUrl = ""), false)
        configured("blank model", custom(model = ""), false)
        configured("custom with a blank API key", custom(apiKey = ""), true)
        configured("hosted provider without an API key", hosted(AiProvider.OPENAI), false)
        configured("hosted provider with an API key", hosted(AiProvider.ANTHROPIC, apiKey = "k"), true)
        configured("Ollama without a key or base URL", hosted(AiProvider.OLLAMA, model = "qwen3:8b"), true)
    }

    @Test
    fun effectiveBaseUrlFallsBackToProviderDefault() {
        AiConfig(provider = AiProvider.OPENROUTER).effectiveBaseUrl shouldBe "https://openrouter.ai"
        AiConfig(provider = AiProvider.OLLAMA, baseUrl = "http://nas:11434").effectiveBaseUrl shouldBe
            "http://nas:11434"
    }

    @Test
    fun aFixedUrlProviderIgnoresAStoredBaseUrl() {
        // The settings screen hides the field for these, so a stored value is a leftover.
        AiConfig(provider = AiProvider.OPENROUTER, baseUrl = "http://nas:11434").effectiveBaseUrl shouldBe
            "https://openrouter.ai"
    }

    @Test
    fun customProviderStaysLastInThePicker() {
        // The settings dropdown renders entries in declaration order; fully manual setup must
        // remain the final option.
        AiProvider.entries.last() shouldBe AiProvider.CUSTOM
    }

    @Test
    fun appLanguageFallsBackToTheSystemLanguageOnlyWhenUnset() {
        // Null in settings means "follow the system", which is still a language a prompt can use.
        snapshot(appLanguage = null).toAiConfig(systemLanguage = "fr").appLanguage shouldBe "fr"
        // An explicit choice wins, so a background job without the UI still prompts in it.
        snapshot(appLanguage = "nl").toAiConfig(systemLanguage = "fr").appLanguage shouldBe "nl"
        snapshot(appLanguage = null).toAiConfig().appLanguage shouldBe null
    }

    private fun snapshot(appLanguage: String?) =
        SettingsSnapshot(
            installationId = "i",
            appLanguage = appLanguage,
            aiEnabled = true,
            aiProvider = AiProvider.CUSTOM,
            aiBaseUrl = "https://x",
            aiModel = "m",
        )

    private fun hosted(
        provider: AiProvider,
        model: String = "m",
        apiKey: String = "",
    ) = AiConfig(enabled = true, provider = provider, model = model, apiKey = apiKey)

    private fun custom(
        enabled: Boolean = true,
        baseUrl: String = "https://x",
        apiKey: String = "",
        model: String = "m",
    ) = AiConfig(enabled = enabled, provider = AiProvider.CUSTOM, baseUrl = baseUrl, apiKey = apiKey, model = model)
}
