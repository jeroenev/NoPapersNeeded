package dev.npn.app.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.npn.app.platform.FolderPick
import dev.npn.app.platform.recentLogTail
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.WhileSubscribedTimeout
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.reasonText
import dev.npn.app.ui.common.uiState
import dev.npn.app.ui.common.uiText
import dev.npn.app.ui.diagnostics.ProblemReportState
import dev.npn.app.ui.diagnostics.ProblemReporter
import dev.npn.app.ui.diagnostics.buildProblemReport
import dev.npn.core.ai.AiConfig
import dev.npn.core.ai.AiModelCatalog
import dev.npn.core.ai.AiProvider
import dev.npn.core.ai.AiSelfTest
import dev.npn.core.ai.AiSelfTestReport
import dev.npn.core.app.LibrarySession
import dev.npn.core.app.ReminderSettings
import dev.npn.core.model.FieldDef
import dev.npn.core.model.LibrarySort
import dev.npn.core.model.ReviewMode
import dev.npn.core.rules.AutoMatchRule
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import dev.npn.core.settings.toAiConfig
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.watch.liesInLibrary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no_papers_needed.composeapp.generated.resources.*

/**
 * Settings screen view model. Device settings go through the one [SettingsRepository.edit]
 * mutation, so a pane edits a field with `edit { it.copy(field = value) }` and there is no
 * per-setting forwarder to keep in sync. The library's own settings (review mode, storage path,
 * trash retention) are written through the session; they, and the device settings that need
 * surrounding logic (provider switch clears the stale model list), keep their own methods.
 *
 * Extends [MessagesViewModel] so a failed write (properties-file I/O, storage errors) surfaces as a
 * "Could not update …" snackbar instead of being silently swallowed — every write is routed
 * through [launchReporting].
 */
@Suppress("LargeClass") // Grew past the cap as develop merged several panes' logic; splitting it out is a follow-up.
class SettingsViewModel(
    private val settings: SettingsRepository,
    session: LibrarySession,
    /**
     * How the AI self-test is run. Injectable so [runAiSelfTest]'s consequence — switching AI page
     * reading off — is testable without an endpoint; production always uses [AiSelfTest.run].
     */
    private val selfTest: suspend (AiConfig) -> AiSelfTestReport = AiSelfTest::run,
    /** Whether a folder lies in the library; see [liesInLibrary]. */
    private val inLibrary: suspend (folder: String, library: String) -> Boolean = ::liesInLibrary,
    /** What the screen's back-stack entry saves for a restored process; a new one opens it afresh. */
    saved: SavedStateHandle = SavedStateHandle(),
    /** Where the diagnostics report's counts and log scrub run; a test passes its dispatcher. */
    compute: CoroutineDispatcher = Dispatchers.Default,
    /** The recent log tail; a test avoids touching the real log file. */
    readLog: suspend (Long) -> String = ::recentLogTail,
    /** The screen's messages, which its panes' viewmodels send theirs through too. */
    internal val sink: MessageSink = MessageSink(),
) : MessagesViewModel(newViewModelScope(), sink),
    SettingsActions,
    ReminderSettingsActions {
    private val aiSpend = session.aiSpend
    private val reviewConfig = session.reviewConfig
    private val trashRetention = session.trashRetention
    private val reminders = session.reminders
    private val fieldRegistry = session.fieldRegistry
    private val maintenance = session.maintenance

    private val typedRetention =
        TypedSetting<Int>(viewModelScope, savesOnPause = false) { days ->
            reporting(Res.string.common_save_setting_failed) { trashRetention.setTrashRetentionDays(days) }
        }

    /** Serializes the read-modify-write of the watched field set, so two quick ticks cannot lose one. */
    private val reminderFieldWrites = Mutex()

    private val typedReminderLead =
        TypedSetting<Int>(viewModelScope, savesOnPause = false) { days ->
            reporting(Res.string.common_save_setting_failed) { reminders.setLeadDays(days) }
        }

    private val typedText: Map<TextSetting, TypedSetting<String>> =
        TextSetting.entries.associateWith { setting ->
            TypedSetting(viewModelScope) { value ->
                reporting(Res.string.common_save_setting_failed) { settings.edit { setting.with(it, value) } }
            }
        }

    /** This device's settings with what is typed and not saved yet in place of the saved values. */
    private val typedSettings: Flow<SettingsSnapshot> =
        combine(
            settings.settings,
            combine(typedText.map { (setting, typed) -> typed.draft.map { setting to it } }) { it.toList() },
        ) { snapshot, drafts -> snapshot.withTyped(drafts) }

    /** [snapshot] with what is typed into each text field right now in place of the saved values. */
    private fun withTypedNow(snapshot: SettingsSnapshot): SettingsSnapshot =
        snapshot.withTyped(typedText.map { (setting, typed) -> setting to typed.draft.value })

    private data class ReminderDraft(
        val settings: ReminderSettings,
        val leadDays: Int?,
        val notifiesHere: Boolean,
    )

    private val reminderDraft: Flow<ReminderDraft> =
        combine(reminders.settings, typedReminderLead.draft, reminders.notifiesHere) { current, lead, here ->
            ReminderDraft(current, lead, here)
        }

    private val state: StateFlow<SettingsUiState> =
        combine(
            typedSettings,
            combine(trashRetention.trashRetentionDays, typedRetention.draft) { days, typedDays -> days to typedDays },
            reminderDraft,
            aiSpend.summary,
            fieldRegistry.eInvoiceFields,
        ) { snapshot, (days, typedDays), reminder, spend, eInvoice ->
            SettingsUiState(
                snapshot = snapshot,
                trashRetentionDays = typedDays ?: days,
                reminderEnabled = reminder.settings.enabled,
                reminderFieldKeys = reminder.settings.fieldKeys.toSet(),
                reminderLeadDays = reminder.leadDays ?: reminder.settings.leadDays,
                reminderNotifiesHere = reminder.notifiesHere,
                aiSpend = spend,
                eInvoiceFields = eInvoice,
            )
        }.stateIn(viewModelScope, WhileSubscribedTimeout, SettingsUiState(snapshot = settings.settings.value))

    private val reviewMode: StateFlow<ReviewMode> =
        reviewConfig.reviewMode.stateIn(viewModelScope, WhileSubscribedTimeout, ReviewMode.DEFAULT)

    /** Models offered by the configured provider, fetched on demand via [loadAiModels]. */
    private val aiModels = MutableStateFlow(AiModelListState())

    private var aiModelsJob: Job? = null

    /** Verdicts of the last AI self-test, run on demand via [runAiSelfTest]. */
    private val aiSelfTest = MutableStateFlow(AiSelfTestState())

    private var aiSelfTestJob: Job? = null

    /** The field registry in display order (synced via the journal, like [reviewMode]). */
    private val fields: StateFlow<List<FieldDef>> =
        fieldRegistry.fields.stateIn(viewModelScope, WhileSubscribedTimeout, emptyList())

    /** The library's auto-match rules, for the Automation pane's count of those that are on. */
    private val rules: StateFlow<List<AutoMatchRule>?> =
        session.rules.observeRules().stateIn(viewModelScope, WhileSubscribedTimeout, null)

    /** Documents carrying a value per field key, for the field manager's usage column and delete warning. */
    private val fieldUsage: StateFlow<Map<String, Int>> =
        fieldRegistry.usageCounts().stateIn(viewModelScope, WhileSubscribedTimeout, emptyMap())

    /**
     * The pane picked on a wide window, where picking one is a selection rather than navigation
     * ([SettingsScreen]). Kept here rather than in the screen: the change of the app's language
     * that the Appearance pane makes rebuilds the screen, and must leave that pane open.
     */
    private val pickedState = saved.uiState<SettingsCategoryId?>(PICKED_KEY, null)
    val picked: StateFlow<SettingsCategoryId?> = pickedState.flow

    fun pick(id: SettingsCategoryId?) = pickedState.set(id)

    /**
     * What is typed into the table of contents' search. Kept here, as [picked] is: the list leaves
     * the screen when a compact window shows a pane, and a change of language rebuilds it.
     */
    private val categoryQueryState = saved.uiState(CATEGORY_QUERY_KEY, "")
    val categoryQuery: StateFlow<String> = categoryQueryState.flow

    fun searchCategories(query: String) = categoryQueryState.set(query)

    /** The field manager's open dialog; see [FieldDialog]. */
    private val fieldDialog = saved.uiState<FieldDialog?>(FIELD_DIALOG_KEY, null)

    internal fun openFieldDialog(dialog: FieldDialog?) = fieldDialog.set(dialog)

    /** The bundle a "Report a problem" tap built, from building to handed-off. */
    private val problemReporter =
        ProblemReporter(viewModelScope, compute, ::message) {
            buildProblemReport(shownSettings(), session, readLog, session.log)
        }
    private val problemReport = problemReporter.state

    init {
        viewModelScope.launch { reportVerificationFailures() }
    }

    /** Everything a settings pane shows, as one value. */
    internal val paneState: StateFlow<SettingsPaneState> =
        combine(
            state,
            aiModels,
            aiSelfTest,
            combine(reviewMode, rules, ::SettingsCore),
            combine(fields, fieldUsage, fieldDialog.flow, problemReport, ::PaneExtras),
        ) { ui, models, selfTest, core, extras ->
            SettingsPaneState(
                settings = ui,
                aiModels = models,
                aiSelfTest = selfTest,
                reviewMode = core.reviewMode,
                fields = extras.fields,
                fieldUsage = extras.usage,
                fieldDialog = extras.dialog,
                rules = core.rules,
                problemReport = extras.problemReport,
            )
        }.stateIn(
            viewModelScope,
            WhileSubscribedTimeout,
            SettingsPaneState(
                state.value,
                aiModels.value,
                aiSelfTest.value,
                reviewMode.value,
                fields.value,
                fieldUsage.value,
                fieldDialog.value,
                rules = rules.value,
                problemReport = problemReport.value,
            ),
        )

    private class PaneExtras(
        val fields: List<FieldDef>,
        val usage: Map<String, Int>,
        val dialog: FieldDialog?,
        val problemReport: ProblemReportState,
    )

    override fun setEInvoiceFields(enabled: Boolean) =
        launchReporting(Res.string.common_save_setting_failed) { fieldRegistry.setEInvoiceFields(enabled) }

    override fun saveField(def: FieldDef) =
        launchReporting(Res.string.common_save_field_failed) { fieldRegistry.upsert(def) }

    override fun removeField(
        key: String,
        clearValues: Boolean,
    ) = launchReporting(Res.string.common_settings_remove_field_failed) { fieldRegistry.remove(key, clearValues) }

    override fun moveField(
        key: String,
        delta: Int,
    ) = launchReporting(Res.string.common_settings_move_field_failed) { fieldRegistry.move(key, delta) }

    override fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) =
        launchReporting(Res.string.common_save_setting_failed) { settings.edit(transform) }

    override fun setTrashRetentionDays(days: Int?) =
        if (days ==
            null
        ) {
            typedRetention.withhold()
        } else {
            typedRetention.type(days)
        }

    override fun doneTypingTrashRetention() = typedRetention.flush()

    override fun setRemindersEnabled(enabled: Boolean) =
        launchReporting(Res.string.common_save_setting_failed) { reminders.setEnabled(enabled) }

    override fun setReminderField(
        key: String,
        selected: Boolean,
    ) {
        viewModelScope.launch {
            reminderFieldWrites.withLock {
                reporting(Res.string.common_save_setting_failed) {
                    val current = reminders.settings.first().fieldKeys
                    reminders.setFieldKeys(if (selected) current + key else current - key)
                }
            }
        }
    }

    override fun setReminderLeadDays(days: Int?) =
        if (days == null) {
            typedReminderLead.withhold()
        } else {
            typedReminderLead.type(days)
        }

    override fun doneTypingReminderLead() = typedReminderLead.flush()

    override fun setReminderNotifiesHere(notify: Boolean) =
        launchReporting(Res.string.common_save_setting_failed) { reminders.setNotifiesHere(notify) }

    override fun type(
        setting: TextSetting,
        value: String,
    ) = typedText.getValue(setting).type(value)

    override fun doneTyping(setting: TextSetting) = typedText.getValue(setting).flush()

    override fun setAiProvider(provider: AiProvider) =
        launchReporting(Res.string.common_save_setting_failed) {
            aiModelsJob?.cancel()
            aiModels.value = AiModelListState()
            if (settings.settings.first().aiProvider != provider) {
                typedText.getValue(TextSetting.AI_BASE_URL).discard()
                typedText.getValue(TextSetting.AI_API_KEY).discard()
            }
            settings.edit {
                if (it.aiProvider == provider) it else it.copy(aiProvider = provider, aiBaseUrl = "", aiApiKey = "")
            }
        }

    /** The settings as the screen shows them, typed values included, for a request made from it. */
    private suspend fun shownSettings(): SettingsSnapshot = withTypedNow(settings.settings.first())

    override fun loadAiModels() {
        aiModelsJob?.cancel()
        aiModelsJob =
            viewModelScope.launch {
                aiModels.value = AiModelListState(loading = true)
                val config = shownSettings().toAiConfig()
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
                val config = shownSettings().toAiConfig()
                val report = selfTest(config)
                // The endpoint can be edited while its paid probes run. Its verdict applies only
                // to what was tested, never to the replacement model or its OCR preference.
                if (shownSettings().toAiConfig() != config) {
                    aiSelfTest.value = AiSelfTestState()
                    return@launch
                }
                val turnedOff = report.provesAiOcrCannotWork && config.ocrAuto && turnOffAiOcr(config)
                val expected = if (turnedOff) config.copy(ocrAuto = false) else config
                aiSelfTest.value =
                    if (shownSettings().toAiConfig() == expected) {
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
                    val shown = withTypedNow(current)
                    turnedOff = shown.toAiConfig() == tested
                    if (turnedOff) current.copy(aiOcrAuto = false) else current
                }
            }
        return saved && turnedOff
    }

    /** Say once why a check failed, whichever screen started it, and clear it so no other says it again. */
    private suspend fun reportVerificationFailures() {
        maintenance.verification.collect { run ->
            val failure = run.failure ?: return@collect
            maintenance.clearVerification()
            message(uiText(Res.string.common_settings_verify_failed, failure.reasonText()))
        }
    }

    override fun reportProblem() = problemReporter.reportProblem()

    override fun problemReportHandled() = problemReporter.problemReportHandled()

    override fun problemReportFailed(failure: Throwable) = problemReporter.problemReportFailed(failure)

    override fun resetAiSpend() =
        launchReporting(Res.string.common_settings_ai_spend_reset_failed) {
            aiSpend.reset()
            message(uiText(Res.string.common_settings_ai_spend_reset_done))
        }

    /** A library folder was picked that has no path on the device (a cloud provider's). */
    fun folderNotOnDevice() = message(uiText(Res.string.common_folder_not_on_device))

    override fun watchedFolderPicked(pick: FolderPick) {
        when (pick) {
            is FolderPick.Location -> watch(pick.value)

            FolderPick.AccessNotKept -> message(uiText(Res.string.common_folder_access_not_kept_watched))

            // No access could watch it, so the pick changes nothing.
            FolderPick.Unusable -> Unit
        }
    }

    /** Watch the folder at [location], unless it lies in the library: its files are the library's already. */
    private fun watch(location: String) =
        launchReporting(Res.string.common_save_setting_failed) {
            val library = settings.settings.first().libraryLocation
            if (library != null && inLibrary(location, library)) {
                message(uiText(Res.string.common_folder_in_library_watched))
            } else {
                settings.edit { it.copy(watchedFolder = location) }
            }
        }

    override fun setUntaggedOnlyMode() =
        launchReporting(Res.string.common_settings_review_workflow_failed) {
            reviewConfig.setReviewMode(ReviewMode.UNTAGGED_ONLY)
        }

    override fun setInboxWorkflowMode(migration: ReviewMigration) =
        launchReporting(Res.string.common_settings_review_workflow_failed) {
            when (migration) {
                ReviewMigration.MARK_ALL -> reviewConfig.markReviewedForMigration(onlyTagged = false)
                ReviewMigration.MARK_TAGGED -> reviewConfig.markReviewedForMigration(onlyTagged = true)
                ReviewMigration.MARK_NONE -> Unit
            }
            reviewConfig.setReviewMode(ReviewMode.INBOX_WORKFLOW)
        }

    private companion object {
        const val PICKED_KEY = "settings.picked"
        const val CATEGORY_QUERY_KEY = "settings.categoryQuery"
        const val FIELD_DIALOG_KEY = "settings.fieldDialog"
    }
}

/** This snapshot with each typed value of [drafts] in place of the saved one. */
private fun SettingsSnapshot.withTyped(drafts: List<Pair<TextSetting, String?>>): SettingsSnapshot =
    drafts.fold(this) { snapshot, (setting, typed) -> typed?.let { setting.with(snapshot, it) } ?: snapshot }

/** The library's settings combined for the pane registry. */
private data class SettingsCore(
    val reviewMode: ReviewMode,
    val rules: List<AutoMatchRule>?,
)
