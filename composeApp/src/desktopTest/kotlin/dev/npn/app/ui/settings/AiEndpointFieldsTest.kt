@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.npn.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import dev.npn.app.EnglishLocaleTest
import dev.npn.app.ui.click
import dev.npn.app.ui.closing
import dev.npn.app.ui.editableText
import dev.npn.app.ui.has
import dev.npn.app.ui.isEditable
import dev.npn.app.ui.nodes
import dev.npn.app.ui.onUiThread
import dev.npn.app.ui.texts
import dev.npn.app.ui.theme.NpnTheme
import dev.npn.core.ai.AiCheck
import dev.npn.core.ai.AiCheckOutcome
import dev.npn.core.ai.AiCheckStatus
import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiSelfTestReport
import dev.npn.core.secrets.SecretFailure
import dev.npn.core.settings.SettingsSnapshot
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import no_papers_needed.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import kotlin.test.Test

/**
 * The AI endpoint's text fields against a real composition, with saved settings that come back on
 * their own schedule, the way a settings file written out whole does: what is typed shows at once
 * and is what gets saved, whatever the saved value says meanwhile.
 */
class AiEndpointFieldsTest : EnglishLocaleTest() {
    @Test
    fun keysTypedBeforeTheSavedValueCatchesUpAreKept() =
        onUiThread {
            for (field in Field.entries) {
                pane {
                    type(field, "a")
                    type(field, "b")
                    withClue(field) {
                        if (field != Field.API_KEY) shown(field) shouldBe field.start + "ab"
                        typed(field).last() shouldBe field.start + "ab"
                    }
                }
            }
        }

    /** A keystroke's own value coming back late is no edit; a value changed elsewhere replaces the text. */
    @Test
    fun onlyAValueChangedElsewhereReplacesWhatIsTyped() =
        onUiThread {
            pane {
                type(Field.BASE_URL, "a")
                type(Field.BASE_URL, "b")
                persisted = persisted.copy(aiBaseUrl = Field.BASE_URL.start + "a")
                scene.render()
                shown(Field.BASE_URL) shouldBe Field.BASE_URL.start + "ab"
                persisted = persisted.copy(aiBaseUrl = Field.BASE_URL.start + "ab")
                scene.render()
                shown(Field.BASE_URL) shouldBe Field.BASE_URL.start + "ab"

                // Another provider drops the base URL of the one before.
                persisted = persisted.copy(aiBaseUrl = "")
                scene.render()
                shown(Field.BASE_URL) shouldBe ""
            }
        }

    /** Leaving a field saves what was typed in it, without waiting for the pause. */
    @Test
    fun leavingAFieldSavesIt() =
        onUiThread {
            pane {
                type(Field.BASE_URL, "a")
                done shouldBe emptyList()
                type(Field.MODEL, "b")
                done shouldBe listOf(TextSetting.AI_BASE_URL)
            }
        }

    /**
     * The field of a key the keyring withholds is empty already, so clearing it cannot give the key up:
     * a button does, and goes with the key.
     */
    @Test
    fun aKeyThatCannotBeReadCanBeRemoved() =
        onUiThread {
            pane {
                scene.has { FORGET in it.texts() } shouldBe false
                persisted = persisted.copy(aiApiKey = "", aiApiKeyInKeyring = true, aiApiKeyUnreadable = true)
                scene.render()

                scene.click { FORGET in it.texts() }
                scene.render()

                persisted.aiApiKeyInKeyring shouldBe false
                scene.has { FORGET in it.texts() } shouldBe false
            }
        }

    /** A self-test that got no key from the keyring says so in the app's language, not the exception's words. */
    @Test
    fun aSelfTestWithoutTheSavedKeySaysWhy() =
        onUiThread {
            pane {
                val failed = AiCheckOutcome(AiCheck.API, AiCheckStatus.FAILED, keyFailure = SecretFailure.UNAVAILABLE)
                selfTest = AiSelfTestState(report = AiSelfTestReport(listOf(failed)))
                scene.render()
                val reason = runBlocking { getString(Res.string.common_keyring_unavailable) }

                scene.has { node -> node.texts().any { reason in it } } shouldBe true
            }
        }

    /** The three fields, by label, with what the saved settings hold in each. */
    private enum class Field(
        val label: String,
        val start: String,
        val setting: TextSetting,
    ) {
        BASE_URL("Server URL", "http://192.168.1.20:11434", TextSetting.AI_BASE_URL),
        API_KEY("API key", "sk-", TextSetting.AI_API_KEY),
        MODEL("Model", "qwen3:8", TextSetting.AI_MODEL),
    }

    private inner class Pane : AiSettingsActions {
        /** The settings as saved; never caught up here, as a slow write would not be yet. */
        var persisted by mutableStateOf(
            SettingsSnapshot(
                installationId = "test",
                aiEnabled = true,
                aiProvider = AiProvider.CUSTOM,
                aiBaseUrl = Field.BASE_URL.start,
                aiApiKey = Field.API_KEY.start,
                aiModel = Field.MODEL.start,
            ),
        )
        var selfTest by mutableStateOf(AiSelfTestState())
        private val values = mutableListOf<Pair<TextSetting, String>>()
        val done = mutableListOf<TextSetting>()
        val scene =
            ImageComposeScene(WIDTH, HEIGHT) {
                NpnTheme(darkTheme = false) {
                    Column {
                        AiSettingsContent(
                            AiSettingsState(persisted, selfTest = selfTest),
                            this@Pane,
                            onOpenSpendKind = {},
                        )
                    }
                }
            }

        /** Every value handed on as typed into [field]. */
        fun typed(field: Field): List<String> = values.filter { it.first == field.setting }.map { it.second }

        fun field(field: Field): SemanticsNode =
            scene.nodes().first { node ->
                node.isEditable() &&
                    node.config
                        .getOrNull(SemanticsProperties.Text)
                        .orEmpty()
                        .any { it.text == field.label }
            }

        fun shown(field: Field): String? = field(field).editableText()

        /** Type [key] at the end of what [field] shows, as a keyboard does, and let the screen draw it. */
        fun type(
            field: Field,
            key: String,
        ) {
            field(field).config[SemanticsActions.RequestFocus].action?.invoke()
            scene.render()
            val end = field(field).config[SemanticsProperties.EditableText].length
            field(field).config[SemanticsActions.SetSelection].action?.invoke(end, end, false)
            scene.render()
            field(field).config[SemanticsActions.InsertTextAtCursor].action?.invoke(AnnotatedString(key))
            scene.render()
        }

        override fun type(
            setting: TextSetting,
            value: String,
        ) {
            values += setting to value
        }

        override fun doneTyping(setting: TextSetting) {
            done += setting
        }

        override fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) {
            persisted = transform(persisted)
        }

        override fun setAiProvider(provider: AiProvider) = Unit

        override fun loadAiModels() = Unit

        override fun runAiSelfTest() = Unit

        override fun resetAiSpend() = Unit
    }

    private fun pane(block: Pane.() -> Unit) {
        val pane = Pane()
        pane.scene.closing {
            render()
            pane.block()
        }
    }

    private companion object {
        const val WIDTH = 900
        const val HEIGHT = 3_000
        const val FORGET = "Remove the saved key"
    }
}
