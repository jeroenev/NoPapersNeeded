package dev.npn.app.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.WhileSubscribedTimeout
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.uiState
import dev.npn.core.app.FieldRegistry
import dev.npn.core.app.ReminderSettings
import dev.npn.core.app.RemindersFacade
import dev.npn.core.app.ReviewConfigFacade
import dev.npn.core.app.TrashRetentionFacade
import dev.npn.core.app.TrashSettings
import dev.npn.core.model.FieldDef
import dev.npn.core.model.ReviewMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no_papers_needed.composeapp.generated.resources.*

/**
 * What the Documents pane shows: the library's own settings, synced through its journal, in which an
 * unsaved edit of a setting typed into a field shows first.
 */
internal data class DocumentSettingsState(
    /** The field registry in display order; empty until it loads. */
    val fields: List<FieldDef> = emptyList(),
    /** The library's E-invoice fields setting ([FieldRegistry.eInvoiceFields]). */
    val eInvoiceFields: Boolean = false,
    val reviewMode: ReviewMode = ReviewMode.DEFAULT,
    val reminderEnabled: Boolean = false,
    val reminderFieldKeys: Set<String> = emptySet(),
    val reminderLeadDays: Int = ReminderSettings.DEFAULT_LEAD_DAYS,
    /** Whether this device shows reminder notifications; the other reminder settings are the library's. */
    val reminderNotifiesHere: Boolean = true,
    val trashRetentionDays: Int = TrashSettings.DEFAULT_TRASH_RETENTION_DAYS,
)

/** Choice offered by the 1->2 (UNTAGGED_ONLY -> INBOX_WORKFLOW) migration prompt. */
enum class ReviewMigration { MARK_ALL, MARK_TAGGED, MARK_NONE }

/** The Documents pane: the field manager, the review workflow, reminders and the trash's retention. */
internal class DocumentSettingsViewModel(
    private val fieldRegistry: FieldRegistry,
    private val reviewConfig: ReviewConfigFacade,
    private val reminders: RemindersFacade,
    trashRetention: TrashRetentionFacade,
    /** Keeps the open field dialog for a restored process. */
    saved: SavedStateHandle = SavedStateHandle(),
    sink: MessageSink = MessageSink(),
) : MessagesViewModel(newViewModelScope(), sink) {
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

    private data class ReminderDraft(
        val settings: ReminderSettings,
        val leadDays: Int?,
        val notifiesHere: Boolean,
    )

    private val reminderDraft: Flow<ReminderDraft> =
        combine(reminders.settings, typedReminderLead.draft, reminders.notifiesHere) { current, lead, here ->
            ReminderDraft(current, lead, here)
        }

    val state: StateFlow<DocumentSettingsState> =
        combine(
            fieldRegistry.fields,
            fieldRegistry.eInvoiceFields,
            reviewConfig.reviewMode,
            reminderDraft,
            combine(trashRetention.trashRetentionDays, typedRetention.draft) { days, typed -> typed ?: days },
        ) { fields, eInvoice, reviewMode, reminder, retentionDays ->
            DocumentSettingsState(
                fields = fields,
                eInvoiceFields = eInvoice,
                reviewMode = reviewMode,
                reminderEnabled = reminder.settings.enabled,
                reminderFieldKeys = reminder.settings.fieldKeys.toSet(),
                reminderLeadDays = reminder.leadDays ?: reminder.settings.leadDays,
                reminderNotifiesHere = reminder.notifiesHere,
                trashRetentionDays = retentionDays,
            )
        }.stateIn(viewModelScope, WhileSubscribedTimeout, DocumentSettingsState())

    /** Documents carrying a value per field key, for the field manager's usage column and delete warning. */
    val fieldUsage: StateFlow<Map<String, Int>> =
        fieldRegistry.usageCounts().stateIn(viewModelScope, WhileSubscribedTimeout, emptyMap())

    private val dialogState = saved.uiState<FieldDialog?>(FIELD_DIALOG_KEY, null)

    /** The field manager's open dialog; see [FieldDialog]. */
    val fieldDialog: StateFlow<FieldDialog?> = dialogState.flow

    /** Open the field manager's [dialog], or change what it holds; null closes it. */
    fun openFieldDialog(dialog: FieldDialog?) = dialogState.set(dialog)

    /** Turn the library's E-invoice fields on (adding them) or off (keeping them, reading no more). */
    fun setEInvoiceFields(enabled: Boolean) =
        launchReporting(Res.string.common_save_setting_failed) { fieldRegistry.setEInvoiceFields(enabled) }

    /** Add [def] to the registry, or replace the field with its key. */
    fun saveField(def: FieldDef) = launchReporting(Res.string.common_save_field_failed) { fieldRegistry.upsert(def) }

    /** Remove the field [key], and with [clearValues] its values on every document. */
    fun removeField(
        key: String,
        clearValues: Boolean,
    ) = launchReporting(Res.string.common_settings_remove_field_failed) { fieldRegistry.remove(key, clearValues) }

    /** Swap [key] with its neighbour in registry order; a move past either end is a no-op. */
    fun moveField(
        key: String,
        delta: Int,
    ) = launchReporting(Res.string.common_settings_move_field_failed) { fieldRegistry.move(key, delta) }

    /**
     * Edit how many days the library's trash keeps a document; null while the field holds no number
     * in range, which leaves the last one unsaved. Saved only when the field loses focus
     * ([doneTypingTrashRetention]) or the screen is left, never on a pause: the purge acts on each
     * saved value at once and for good, on every device, so a number passed on the way to another
     * (the 1 of 14) must not be saved.
     */
    fun setTrashRetentionDays(days: Int?) =
        if (days == null) {
            typedRetention.withhold()
        } else {
            typedRetention.type(days)
        }

    /** The trash retention field lost focus: save what was typed in it now. */
    fun doneTypingTrashRetention() = typedRetention.flush()

    /** Turn the library's reminders on or off; turning them on chooses the seeded due date when available. */
    fun setRemindersEnabled(enabled: Boolean) =
        launchReporting(Res.string.common_save_setting_failed) { reminders.setEnabled(enabled) }

    /** Watch or stop watching the DATE field [key] for reminders. */
    fun setReminderField(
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

    /** How many days before a due date the notification window opens; null while the field holds no valid number. */
    fun setReminderLeadDays(days: Int?) =
        if (days == null) {
            typedReminderLead.withhold()
        } else {
            typedReminderLead.type(days)
        }

    /** The lead-days field lost focus: save what was typed in it now. */
    fun doneTypingReminderLead() = typedReminderLead.flush()

    /** Whether this device shows reminder notifications; other devices keep their own choice. */
    fun setReminderNotifiesHere(notify: Boolean) =
        launchReporting(Res.string.common_save_setting_failed) { reminders.setNotifiesHere(notify) }

    /** Switch to UNTAGGED_ONLY. No migration prompt (the stored reviewed flag is ignored). */
    fun setUntaggedOnlyMode() =
        launchReporting(Res.string.common_settings_review_workflow_failed) {
            reviewConfig.setReviewMode(ReviewMode.UNTAGGED_ONLY)
        }

    /**
     * Switch to INBOX_WORKFLOW, running the chosen one-shot migration of the reviewed marker.
     * Order: run the migration writes first, then set the mode, so the flag state is ready when
     * the mode flips.
     */
    fun setInboxWorkflowMode(migration: ReviewMigration) =
        launchReporting(Res.string.common_settings_review_workflow_failed) {
            when (migration) {
                ReviewMigration.MARK_ALL -> reviewConfig.markReviewedForMigration(onlyTagged = false)
                ReviewMigration.MARK_TAGGED -> reviewConfig.markReviewedForMigration(onlyTagged = true)
                ReviewMigration.MARK_NONE -> Unit
            }
            reviewConfig.setReviewMode(ReviewMode.INBOX_WORKFLOW)
        }

    private companion object {
        const val FIELD_DIALOG_KEY = "settings.fieldDialog"
    }
}
