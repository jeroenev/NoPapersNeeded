package dev.npn.app

import androidx.lifecycle.ViewModelStore
import dev.npn.app.ui.common.uiText
import dev.npn.app.ui.settings.SettingsViewModel
import dev.npn.app.ui.settings.TextSetting
import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiReasoningLevel
import dev.npn.core.ai.AiTagging
import dev.npn.core.secrets.SecretFailure
import dev.npn.core.secrets.SecretStoreException
import dev.npn.core.settings.KeyringSettings
import dev.npn.core.testing.FakeSecretStore
import dev.npn.core.util.NpnLog
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test

/** The AI endpoint on the AI settings pane: provider, base URL, key, model and tagging limits. */
class SettingsAiEndpointTest : FakeSessionTest() {
    private val screen by lazy { settingsVm() }

    private fun vm() = aiSettingsVm(settings, screen)

    /**
     * A restored process shows the AI pane with the endpoint address the user typed: a viewmodel
     * that goes saves what was typed into it, so the new one reads it back as saved.
     */
    @Test
    fun aRestoredProcessShowsTheTypedEndpoint() =
        runTest(dispatcher) {
            val screen = recreatable { settingsVm(saved = it) }
            aiSettingsVm(settings, screen.vm).type(TextSetting.AI_BASE_URL, "http://192.168.1.20:11434")
            runCurrent()

            val restored = screen.recreate(this, { it.aiDrafts.shown })
            val model = aiSettingsVm(settings, restored).also { collecting(it.state) }
            runCurrent()
            model.state.value.snapshot.aiBaseUrl shouldBe "http://192.168.1.20:11434"
        }

    @Test
    fun thePaneShowsTheDevicesAiSettings() =
        runTest(dispatcher) {
            settings.updateSettings {
                it.copy(
                    aiEnabled = true,
                    aiProvider = AiProvider.OLLAMA,
                    aiBaseUrl = "http://localhost:11434",
                    aiApiKey = "secret",
                    aiModel = "qwen3:8b",
                    aiReasoningAssistant = AiReasoningLevel.MEDIUM,
                    aiReasoningEdit = AiReasoningLevel.NONE,
                    aiMaxTagsPerDoc = 12,
                    aiMaxNewTagsPerDoc = 7,
                )
            }
            val model = vm()
            collecting(model.state)
            advanceUntilIdle()
            val s = model.state.value.snapshot
            s.aiEnabled shouldBe true
            s.aiProvider shouldBe AiProvider.OLLAMA
            s.aiBaseUrl shouldBe "http://localhost:11434"
            s.aiApiKey shouldBe "secret"
            s.aiModel shouldBe "qwen3:8b"
            s.aiReasoningAssistant shouldBe AiReasoningLevel.MEDIUM
            s.aiReasoningEdit shouldBe AiReasoningLevel.NONE
            s.aiMaxTagsPerDoc shouldBe 12
            s.aiMaxNewTagsPerDoc shouldBe 7
        }

    @Test
    fun aiEditsPersistThroughRepository() =
        runTest(dispatcher) {
            val model = vm()
            model.edit { it.copy(aiEnabled = true) }
            model.setAiProvider(AiProvider.ANTHROPIC)
            model.edit { it.copy(aiBaseUrl = "http://localhost:11434") }
            model.edit { it.copy(aiApiKey = "secret") }
            model.edit { it.copy(aiModel = "qwen3:8b") }
            model.edit { it.copy(aiReasoningAssistant = AiReasoningLevel.HIGH) }
            model.edit { it.copy(aiReasoningEdit = AiReasoningLevel.MEDIUM) }
            model.edit { it.copy(aiMaxTagsPerDoc = 5) }
            model.edit { it.copy(aiMaxNewTagsPerDoc = 3) }
            advanceUntilIdle()
            settings.settingsFlow.value.aiEnabled shouldBe true
            settings.settingsFlow.value.aiProvider shouldBe AiProvider.ANTHROPIC
            settings.settingsFlow.value.aiBaseUrl shouldBe "http://localhost:11434"
            settings.settingsFlow.value.aiApiKey shouldBe "secret"
            settings.settingsFlow.value.aiModel shouldBe "qwen3:8b"
            settings.settingsFlow.value.aiReasoningAssistant shouldBe AiReasoningLevel.HIGH
            settings.settingsFlow.value.aiReasoningEdit shouldBe AiReasoningLevel.MEDIUM
            settings.settingsFlow.value.aiMaxTagsPerDoc shouldBe 5
            settings.settingsFlow.value.aiMaxNewTagsPerDoc shouldBe 3
        }

    /**
     * Each save of a device setting writes the whole settings file: what is typed into an endpoint
     * field shows at once, and only the last value is saved, once typing pauses.
     */
    @Test
    fun anEndpointFieldIsSavedOnceTypingPauses() =
        runTest(dispatcher) {
            val model = vm()
            collecting(model.state)
            val writes = collecting(settings.settingsFlow.map { it.aiBaseUrl })
            for (typed in listOf("http://192", "http://192.168.1.20:11434")) {
                model.type(TextSetting.AI_BASE_URL, typed)
                runCurrent()
                model.state.value.snapshot.aiBaseUrl shouldBe typed
            }
            settings.settingsFlow.value.aiBaseUrl shouldBe ""

            advanceUntilIdle()

            writes shouldContainExactly listOf("", "http://192.168.1.20:11434")
            model.state.value.snapshot.aiBaseUrl shouldBe "http://192.168.1.20:11434"
        }

    /** Leaving a field, or the screen, saves what was typed in it at once. */
    @Test
    fun anEndpointFieldIsSavedWhenLeft() =
        runTest(dispatcher) {
            val model = vm()
            val store = ViewModelStore().apply { put("settings", screen) }

            model.type(TextSetting.AI_MODEL, "qwen3:8b")
            model.doneTyping(TextSetting.AI_MODEL)
            runCurrent()
            settings.settingsFlow.value.aiModel shouldBe "qwen3:8b"

            model.type(TextSetting.AI_API_KEY, "sk-secret")
            runCurrent()
            store.clear()
            advanceUntilIdle()
            settings.settingsFlow.value.aiApiKey shouldBe "sk-secret"
        }

    /** Without a keyring the key is not saved, the user is told why, and what was typed stays in the field. */
    @Test
    fun aKeyTheSystemKeyringRefusesIsReported() =
        runTest(dispatcher) {
            val model = vm()
            collecting(model.state)
            val messages = collecting(screen.messages)
            settings.failEdit = { throw SecretStoreException(SecretFailure.UNAVAILABLE) }

            model.type(TextSetting.AI_API_KEY, "sk-secret")
            advanceUntilIdle()

            messages.map { it.text } shouldContainExactly
                listOf(uiText(Res.string.common_save_setting_failed, uiText(Res.string.common_keyring_unavailable)))
            model.state.value.snapshot.aiApiKey shouldBe "sk-secret"
        }

    /**
     * A typed key goes to the keyring, not into the settings. After a restart a request made from the
     * screen waits for it to be read, and one typed since wins over it.
     */
    @Test
    fun aRequestFromTheScreenHasTheKeyFromTheKeyring() =
        runTest(dispatcher) {
            val keyring = FakeSecretStore()

            fun drafts() =
                SettingsViewModel(KeyringSettings(settings, keyring, NpnLog.None), session.maintenance).aiDrafts

            drafts().run {
                type(TextSetting.AI_API_KEY, "sk-saved")
                doneTyping(TextSetting.AI_API_KEY)
            }
            advanceUntilIdle()
            settings.settingsFlow.value.aiApiKey shouldBe ""
            keyring.secrets.values.toList() shouldContainExactly listOf("sk-saved")

            val restarted = drafts()
            restarted.shown.first().aiApiKey shouldBe ""
            restarted.current().aiApiKey shouldBe "sk-saved"
            restarted.type(TextSetting.AI_API_KEY, "sk-typed")
            restarted.current().aiApiKey shouldBe "sk-typed"
        }

    /** A base URL typed for one provider is not saved for the next. */
    @Test
    fun switchingProviderDropsATypedBaseUrl() =
        runTest(dispatcher) {
            val model = vm()
            collecting(model.state)
            model.setAiProvider(AiProvider.CUSTOM)
            advanceUntilIdle()

            model.type(TextSetting.AI_BASE_URL, "http://192.168.1.20:11434")
            model.setAiProvider(AiProvider.OLLAMA)
            advanceUntilIdle()

            settings.settingsFlow.value.aiBaseUrl shouldBe ""
            model.state.value.snapshot.aiBaseUrl shouldBe ""
        }

    /** The previous provider's key, saved or typed, never goes to the next provider's server. */
    @Test
    fun switchingProviderDropsTheApiKey() =
        runTest(dispatcher) {
            settings.updateSettings { it.copy(aiProvider = AiProvider.OPENAI, aiApiKey = "sk-saved") }
            val model = vm()
            collecting(model.state)

            model.setAiProvider(AiProvider.OPENAI)
            advanceUntilIdle()
            settings.settingsFlow.value.aiApiKey shouldBe "sk-saved"

            model.type(TextSetting.AI_API_KEY, "sk-typed")
            model.setAiProvider(AiProvider.OPENROUTER)
            advanceUntilIdle()

            settings.settingsFlow.value.aiApiKey shouldBe ""
            model.state.value.snapshot.aiApiKey shouldBe ""
        }

    @Test
    fun editClampsOutOfRangeValuesInsideTheRepository() =
        runTest(dispatcher) {
            val model = vm()
            // The caller does not clamp: the repository coerces into AiTagging.RANGE / NEW_TAGS_RANGE.
            model.edit { it.copy(aiMaxTagsPerDoc = 999, aiMaxNewTagsPerDoc = -5) }
            advanceUntilIdle()
            settings.settingsFlow.value.aiMaxTagsPerDoc shouldBe AiTagging.MAX_TAGS_PER_DOC
            settings.settingsFlow.value.aiMaxNewTagsPerDoc shouldBe AiTagging.MIN_NEW_TAGS_PER_DOC
        }

    @Test
    fun switchingProviderClearsFetchedModelList() =
        runTest(dispatcher) {
            val model = vm()
            collecting(model.state)
            model.setAiProvider(AiProvider.OLLAMA)
            advanceUntilIdle()
            model.state.value.models.models shouldBe emptyList()
            model.state.value.models.error shouldBe null
            model.state.value.models.loading shouldBe false
        }

    @Test
    fun switchingProviderDropsTheBaseUrlOfThePreviousOne() =
        runTest(dispatcher) {
            settings.updateSettings { it.copy(aiProvider = AiProvider.OLLAMA, aiBaseUrl = "http://192.168.1.20:11434") }
            val model = vm()

            model.setAiProvider(AiProvider.OLLAMA)
            advanceUntilIdle()
            settings.settingsFlow.value.aiBaseUrl shouldBe "http://192.168.1.20:11434"

            model.setAiProvider(AiProvider.ANTHROPIC)
            advanceUntilIdle()
            settings.settingsFlow.value.aiProvider shouldBe AiProvider.ANTHROPIC
            settings.settingsFlow.value.aiBaseUrl shouldBe ""
        }
}
