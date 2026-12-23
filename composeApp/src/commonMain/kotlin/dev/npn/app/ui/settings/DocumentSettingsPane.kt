package dev.npn.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.npn.app.platform.canShowReminderNotifications
import dev.npn.app.platform.rememberNotificationSettingsAction
import dev.npn.app.ui.common.CheckboxRow
import dev.npn.app.ui.common.HelpText
import dev.npn.app.ui.common.NumericField
import dev.npn.app.ui.common.SettingsSection
import dev.npn.app.ui.common.SwitchRow
import dev.npn.app.ui.reminders.ReminderPermissionWarning
import dev.npn.core.app.ReminderSettings
import dev.npn.core.app.ReminderWindow
import dev.npn.core.app.TrashSettings
import dev.npn.core.model.ReviewMode
import no_papers_needed.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/** The Documents pane's viewmodel, in the settings screen's store. */
@Composable
internal fun documentSettingsViewModel(host: SettingsPaneHost): DocumentSettingsViewModel =
    viewModel {
        val session = host.session
        DocumentSettingsViewModel(
            session.fieldRegistry,
            session.reviewConfig,
            session.reminders,
            session.trashRetention,
            createSavedStateHandle(),
            host.screen.sink,
        )
    }

/**
 * What a document looks like and how long it sticks around: which fields exist, whether new
 * documents need an explicit review pass, and how long the trash holds on to deletions.
 */
@Composable
internal fun DocumentSettingsPane(
    host: SettingsPaneHost,
    vm: DocumentSettingsViewModel = documentSettingsViewModel(host),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val usage by vm.fieldUsage.collectAsStateWithLifecycle()
    val dialog by vm.fieldDialog.collectAsStateWithLifecycle()
    SettingsSection(title = stringResource(Res.string.common_settings_document_fields)) {
        FieldsSettingsPane(
            fields = state.fields,
            usage = usage,
            dialog = dialog,
            onDialog = vm::openFieldDialog,
            onSave = vm::saveField,
            onRemove = vm::removeField,
            onMove = vm::moveField,
        )
        SwitchRow(
            label = stringResource(Res.string.einvoice_setting),
            help = stringResource(Res.string.einvoice_setting_help),
            checked = state.eInvoiceFields,
            onCheckedChange = vm::setEInvoiceFields,
        )
    }

    SettingsSection(title = stringResource(Res.string.common_settings_review_workflow)) {
        InboxWorkflowToggle(
            current = state.reviewMode,
            onUntaggedOnly = vm::setUntaggedOnlyMode,
            onInboxWorkflow = vm::setInboxWorkflowMode,
        )
    }

    RemindersSection(state, vm)

    SettingsSection(title = stringResource(Res.string.common_settings_trash)) {
        NumericField(
            value = state.trashRetentionDays,
            onValueChange = vm::setTrashRetentionDays,
            range = TrashSettings.RETENTION_RANGE,
            label = stringResource(Res.string.common_settings_trash_retention_days),
            onInvalid = { vm.setTrashRetentionDays(null) },
            onDone = vm::doneTypingTrashRetention,
        )
        HelpText(stringResource(Res.string.library_trash_retention_zero_help))
        HelpText(stringResource(Res.string.common_settings_syncs_across_devices))
    }
}

/**
 * Reminders watch DATE fields in the library and notify each morning. Which fields and how far ahead
 * are library data (synced through the journal), the same on every device; whether this device
 * notifies, and what it already notified, live in `device.db`. While the platform blocks
 * notifications here, a warning says so and opens the way to allow them; turning reminders on asks.
 */
@Composable
private fun RemindersSection(
    state: DocumentSettingsState,
    vm: DocumentSettingsViewModel,
) {
    val allowNotifications = rememberNotificationSettingsAction()
    val dateFields = state.fields.filter { it.type.isDate }
    SettingsSection(title = stringResource(Res.string.common_settings_reminders)) {
        SwitchRow(
            label = stringResource(Res.string.common_settings_reminders_enabled),
            help = stringResource(Res.string.common_settings_reminders_enabled_help),
            checked = state.reminderEnabled,
            onCheckedChange = { enabled ->
                vm.setRemindersEnabled(enabled)
                if (enabled && state.reminderNotifiesHere && !canShowReminderNotifications()) {
                    allowNotifications?.invoke()
                }
            },
        )
        if (state.reminderEnabled) {
            ReminderPermissionWarning(notifies = state.reminderNotifiesHere)
            if (dateFields.isEmpty()) {
                HelpText(stringResource(Res.string.common_settings_reminders_no_date_fields))
            } else {
                HelpText(stringResource(Res.string.common_settings_reminders_fields_help))
                if (state.reminderFieldKeys.isEmpty()) {
                    HelpText(stringResource(Res.string.common_settings_reminders_no_fields_selected))
                }
                dateFields.forEach { field ->
                    CheckboxRow(
                        label = field.label,
                        checked = field.key in state.reminderFieldKeys,
                        onCheckedChange = { selected -> vm.setReminderField(field.key, selected) },
                    )
                }
            }
            NumericField(
                value = state.reminderLeadDays,
                onValueChange = { vm.setReminderLeadDays(it) },
                range = ReminderSettings.LEAD_DAY_RANGE,
                label = stringResource(Res.string.common_settings_reminders_lead_days),
                supportingText =
                    stringResource(
                        Res.string.common_settings_reminders_lead_days_help,
                        ReminderWindow.OVERDUE_DAYS,
                    ),
                onInvalid = { vm.setReminderLeadDays(null) },
                onDone = vm::doneTypingReminderLead,
            )
            SwitchRow(
                label = stringResource(Res.string.common_settings_reminders_notify_here),
                help = stringResource(Res.string.common_settings_reminders_notify_here_help),
                checked = state.reminderNotifiesHere,
                onCheckedChange = vm::setReminderNotifiesHere,
            )
        }
        HelpText(stringResource(Res.string.common_settings_syncs_across_devices))
    }
}

/**
 * Turning the inbox on is a one-way door for existing documents: they all need a reviewed marker
 * from somewhere, so enabling prompts for which migration to run. Turning it off needs no prompt:
 * the stored flag is simply ignored in the other mode.
 */
@Composable
private fun InboxWorkflowToggle(
    current: ReviewMode,
    onUntaggedOnly: () -> Unit,
    onInboxWorkflow: (ReviewMigration) -> Unit,
) {
    var showMigration by rememberSaveable { mutableStateOf(false) }

    SwitchRow(
        label = stringResource(Res.string.common_settings_enable_inbox),
        help = stringResource(Res.string.common_settings_inbox_help),
        checked = current == ReviewMode.INBOX_WORKFLOW,
        onCheckedChange = { checked -> if (checked) showMigration = true else onUntaggedOnly() },
    )
    HelpText(stringResource(Res.string.common_settings_syncs_across_devices))

    if (showMigration) {
        ReviewMigrationDialog(
            onDismiss = { showMigration = false },
            onChoose = { migration ->
                onInboxWorkflow(migration)
                showMigration = false
            },
        )
    }
}

@Composable
private fun ReviewMigrationDialog(
    onDismiss: () -> Unit,
    onChoose: (ReviewMigration) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(Res.string.common_settings_enable_inbox)) },
        text = { Text(text = stringResource(Res.string.common_settings_inbox_migration_question)) },
        confirmButton = {
            Column {
                TextButton(onClick = { onChoose(ReviewMigration.MARK_ALL) }) {
                    Text(text = stringResource(Res.string.common_settings_mark_all_reviewed))
                }
                TextButton(onClick = { onChoose(ReviewMigration.MARK_TAGGED) }) {
                    Text(text = stringResource(Res.string.common_settings_mark_tagged_reviewed))
                }
                TextButton(onClick = { onChoose(ReviewMigration.MARK_NONE) }) {
                    Text(text = stringResource(Res.string.common_settings_mark_none_reviewed))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(text = stringResource(Res.string.common_cancel)) }
        },
    )
}
