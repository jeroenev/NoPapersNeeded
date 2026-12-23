package dev.npn.app.ui.settings

import androidx.lifecycle.viewModelScope
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.UiText
import dev.npn.app.ui.common.WhileSubscribedTimeout
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.reasonText
import dev.npn.app.ui.common.uiText
import dev.npn.core.ai.AiConfig
import dev.npn.core.ai.AiModelCatalog
import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiSelfTest
import dev.npn.core.ai.AiSelfTestReport
import dev.npn.core.ai.AiSpendLimit
import dev.npn.core.ai.AiSpendSummary
import dev.npn.core.app.AiSpendFacade
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import dev.npn.core.settings.toAiConfig
import dev.npn.core.util.runCatchingCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import no_papers_needed.composeapp.generated.resources.*

/** What the AI pane shows. */
internal data class AiSettingsState(
    /** This device's settings, in which an unsaved edit of an endpoint field shows first. */
    val snapshot: SettingsSnapshot,
    /** The two spend windows, read from this library's ledger on this device. */
    val spend: AiSpendSummary = AiSpendSummary.EMPTY,
    val models: AiModelListState = AiModelListState(),
    val selfTest: AiSelfTestState = AiSelfTestState(),
) {
    /** Whether the endpoint is complete enough to call — what gates the self-test button. */
    val aiConfigured: Boolean get() = snapshot.toAiConfig().configured

    /**
     * Whether the spending limit holds back automatic AI this device has switched on: the same
     * reading [AiSpendLimit] gives the unattended paths, over the 30-day totals shown.
     */
    val aiUnattendedPaused: Boolean
        get() =
            aiConfigured &&
                (snapshot.aiAutoOnOcr || snapshot.aiOcrAuto) &&
                AiSpendLimit.reached(spend.last30Days, snapshot.aiUnattendedLimitUsd)
}

/**
 * Transient state of the AI self-test: [report] is the last run's verdicts (null until one has
 * been run), and [aiOcrTurnedOff] records that this run switched page reading off, so the screen
 * can say so instead of the setting silently flipping under the user.
 */
internal data class AiSelfTestState(
    val running: Boolean = false,
    val report: AiSelfTestReport? = null,
    val aiOcrTurnedOff: Boolean = false,
)

/**
 * Transient state of the settings model picker: the model-id list fetched from the configured
 * provider on demand. [error] carries the failure message of the last fetch (manual model entry
 * always stays available, so an error is only a hint).
 */
internal data class AiModelListState(
    val loading: Boolean = false,
    val models: List<String> = emptyList(),
    val error: UiText? = null,
)

/** What the AI pane changes ([AiSettingsViewModel]). */
internal interface AiSettingsActions {
    /** Change a plain setting, as `edit { it.copy(field = value) }`. */
    fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot)

    /**
     * Type [value] into the field of a device [setting]. It shows at once, and is saved once typing
     * pauses, when [doneTyping] says the field lost focus, or when the screen is left: a save writes
     * the whole settings file, too slow to sit between one key and the next.
     */
    fun type(
        setting: TextSetting,
        value: String,
    )

    /** The field of [setting] lost focus: save what was typed in it now. */
    fun doneTyping(setting: TextSetting)

    /**
     * Switch provider and drop what belonged to the previous endpoint: the model list, the base
     * URL, typed or saved, which the settings screen hides for fixed-URL providers so nobody could
     * clear it there, and the API key, typed or saved, which would otherwise go to the new provider's
     * server (the field is masked, so nobody sees it is still filled).
     */
    fun setAiProvider(provider: AiProvider)

    /**
     * Fetch the model ids the currently configured provider offers (for the model dropdown).
     * Runs against the live settings values, so the user can load models right after typing an
     * API key. Failures land in [AiModelListState.error]; typing a model id manually always works.
     */
    fun loadAiModels()

    /**
     * Diagnose the configured endpoint: reachability, then an answer, then reading an image
     * ([AiSelfTest]). Runs against the live settings values, like [loadAiModels], so it can be run
     * straight after typing a key.
     *
     * A vision check that ran and failed switches AI page reading off, because that setting spends
     * a request per page on a model that cannot produce text — an unattended, paid no-op. It is
     * only ever switched OFF here, never back on: a model proving it can read images is not a
     * reason to start paying per page.
     */
    fun runAiSelfTest()

    /** Delete this library's AI spend ledger on this device after the user confirms it. */
    fun resetAiSpend()
}

/**
 * The AI pane: the endpoint, its model list and self-test, how AI is used on this device, and what it
 * spent on this library. A self-test and a model list being fetched go on while another pane is open.
 */
internal class AiSettingsViewModel(
    private val settings: SettingsRepository,
    private val spend: AiSpendFacade,
    private val drafts: AiEndpointDrafts,
    sink: MessageSink = MessageSink(),
    /**
     * How the AI self-test is run. Injectable so [runAiSelfTest]'s consequence — switching AI page
     * reading off — is testable without an endpoint; production always uses [AiSelfTest.run].
     */
    private val selfTest: suspend (AiConfig) -> AiSelfTestReport = AiSelfTest::run,
) : MessagesViewModel(newViewModelScope(), sink),
    AiSettingsActions {
    /** Models offered by the configured provider, fetched on demand via [loadAiModels]. */
    private val aiModels = MutableStateFlow(AiModelListState())

    private var aiModelsJob: Job? = null

    /** Verdicts of the last AI self-test, run on demand via [runAiSelfTest]. */
    private val aiSelfTest = MutableStateFlow(AiSelfTestState())

    private var aiSelfTestJob: Job? = null

    val state: StateFlow<AiSettingsState> =
        combine(drafts.shown, spend.summary, aiModels, aiSelfTest, ::AiSettingsState)
            .stateIn(viewModelScope, WhileSubscribedTimeout, AiSettingsState(settings.settings.value))

    override fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) =
        launchReporting(Res.string.common_save_setting_failed) { settings.edit(transform) }

    override fun type(
        setting: TextSetting,
        value: String,
    ) = drafts.type(setting, value)

    override fun doneTyping(setting: TextSetting) = drafts.doneTyping(setting)

    override fun setAiProvider(provider: AiProvider) =
        launchReporting(Res.string.common_save_setting_failed) {
            aiModelsJob?.cancel()
            aiModels.value = AiModelListState()
            if (settings.settings.first().aiProvider != provider) {
                drafts.discard(TextSetting.AI_BASE_URL)
                drafts.discard(TextSetting.AI_API_KEY)
            }
            settings.edit {
                if (it.aiProvider == provider) it else it.copy(aiProvider = provider, aiBaseUrl = "", aiApiKey = "")
            }
        }

    override fun loadAiModels() {
        aiModelsJob?.cancel()
        aiModelsJob =
            viewModelScope.launch {
                aiModels.value = AiModelListState(loading = true)
                val config = drafts.current().toAiConfig()
                aiModels.value =
                    runCatchingCancellable { AiModelCatalog.listModels(config) }.fold(
                        onSuccess = { AiModelListState(models = it) },
                        onFailure = { AiModelListState(error = it.reasonText()) },
                    )
            }
    }

    override fun runAiSelfTest() {
        aiSelfTestJob?.cancel()
        aiSelfTestJob =
            viewModelScope.launch {
                aiSelfTest.value = AiSelfTestState(running = true)
                val config = drafts.current().toAiConfig()
                val report = selfTest(config)
                // The endpoint can be edited while its paid probes run. Its verdict applies only
                // to what was tested, never to the replacement model or its OCR preference.
                if (drafts.current().toAiConfig() != config) {
                    aiSelfTest.value = AiSelfTestState()
                    return@launch
                }
                val turnedOff = report.provesAiOcrCannotWork && config.ocrAuto && turnOffAiOcr(config)
                val expected = if (turnedOff) config.copy(ocrAuto = false) else config
                aiSelfTest.value =
                    if (drafts.current().toAiConfig() == expected) {
                        AiSelfTestState(report = report, aiOcrTurnedOff = turnedOff)
                    } else {
                        AiSelfTestState()
                    }
            }
    }

    /** Switch AI page reading off; true once it is, false (and reported) when the write failed. */
    private suspend fun turnOffAiOcr(tested: AiConfig): Boolean {
        var turnedOff = false
        val saved =
            reporting(Res.string.common_save_setting_failed) {
                settings.edit { current ->
                    // Recheck inside the repository's serialized edit: another settings write may
                    // have landed while this one waited. Include unsaved endpoint typing too.
                    val shown = drafts.over(current)
                    turnedOff = shown.toAiConfig() == tested
                    if (turnedOff) current.copy(aiOcrAuto = false) else current
                }
            }
        return saved && turnedOff
    }

    override fun resetAiSpend() =
        launchReporting(Res.string.common_settings_ai_spend_reset_failed) {
            spend.reset()
            message(uiText(Res.string.common_settings_ai_spend_reset_done))
        }
}
