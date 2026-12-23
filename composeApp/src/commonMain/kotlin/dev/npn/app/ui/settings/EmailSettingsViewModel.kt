package dev.npn.app.ui.settings

import androidx.lifecycle.viewModelScope
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.UiText
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.reasonText
import dev.npn.app.ui.common.textRes
import dev.npn.app.ui.common.uiText
import dev.npn.core.mail.MailAccount
import dev.npn.core.mail.MailCheckReport
import dev.npn.core.mail.MailDeviceChoices
import dev.npn.core.mail.MailFacade
import dev.npn.core.mail.MailSaveOutcome
import dev.npn.core.mail.MailState
import dev.npn.core.mail.MailTestOutcome
import dev.npn.core.util.runCatchingCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import no_papers_needed.composeapp.generated.resources.*

/** The Email pane: the library's IMAP account, its password on this device, and checking it now. */
internal class EmailSettingsViewModel(
    private val mail: MailFacade,
    sink: MessageSink = MessageSink(),
) : MessagesViewModel(newViewModelScope(), sink) {
    /** The account, the last check and the credential state. */
    val state: StateFlow<MailState> = mail.state

    /**
     * Save the IMAP account, with [password] when one was typed (null keeps the saved one), and what
     * this device decides for itself ([device]: whether it checks the account, and may log in
     * unencrypted).
     */
    fun saveMailAccount(
        account: MailAccount,
        password: String?,
        device: MailDeviceChoices,
        onSuccess: () -> Unit,
    ) = launchReporting(Res.string.email_save_failed) {
        when (val outcome = mail.saveAccount(account, password, device)) {
            MailSaveOutcome.Saved -> {
                onSuccess()
                message(uiText(Res.string.email_saved))
            }

            MailSaveOutcome.AccountInvalid -> {
                message(uiText(Res.string.email_account_invalid))
            }

            is MailSaveOutcome.CredentialFailed -> {
                message(uiText(Res.string.email_save_failed, uiText(outcome.reason.textRes())))
            }
        }
    }

    /** Remove the password from the OS secret store, leaving the account configured otherwise. */
    fun clearMailPassword(onSuccess: () -> Unit) =
        launchReporting(Res.string.email_save_failed) {
            when (val outcome = mail.clearPassword()) {
                MailSaveOutcome.Saved -> {
                    onSuccess()
                    message(uiText(Res.string.email_password_removed))
                }

                MailSaveOutcome.AccountInvalid -> {
                    message(uiText(Res.string.email_account_invalid))
                }

                is MailSaveOutcome.CredentialFailed -> {
                    message(uiText(Res.string.email_save_failed, uiText(outcome.reason.textRes())))
                }
            }
        }

    /** The email pane opened: read from the keyring whether this device has the password. */
    fun mailPaneOpened() {
        viewModelScope.launch {
            // A keyring that cannot be read is in the mail state; a closed library has nothing to say.
            runCatchingCancellable { mail.lookUpPassword() }
        }
    }

    /** Connect with these values and report only that it worked, without importing anything. */
    fun testMailConnection(
        account: MailAccount,
        password: String?,
        allowPlain: Boolean,
    ) {
        viewModelScope.launch {
            val outcome =
                runCatchingCancellable { mail.testConnection(account, password, allowPlain) }.getOrElse {
                    message(uiText(Res.string.email_test_failed, it.reasonText()))
                    return@launch
                }
            when (outcome) {
                MailTestOutcome.Ok -> {
                    message(uiText(Res.string.email_test_ok))
                }

                is MailTestOutcome.Failed -> {
                    message(uiText(Res.string.email_test_failed, uiText(outcome.reason.textRes())))
                }
            }
        }
    }

    /** Check the saved account now, whatever the switch and interval say. */
    fun checkMailNow() = reportCheck { mail.checkNow() }

    /** Check now, reading again first the emails earlier checks left in the mailbox. */
    fun retryPassedOverMail() = reportCheck { mail.retryPassedOver() }

    private fun reportCheck(check: suspend () -> MailCheckReport) {
        viewModelScope.launch {
            runCatchingCancellable { check() }.fold(
                onSuccess = { report -> checkReportText(report)?.let(::message) },
                onFailure = { message(uiText(Res.string.email_check_failed, it.reasonText())) },
            )
        }
    }

    /** Stop the running mail check after the message in hand; the next check goes on from there. */
    fun cancelMailCheck() = mail.cancelCheck()

    /**
     * What a check did: the first typed reason it stopped on, that it was cancelled, or its counts.
     * Null when it imported documents: the app says so itself, with the way to them.
     */
    private fun checkReportText(report: MailCheckReport): UiText? {
        val error = report.errors.firstOrNull()
        return when {
            error != null -> {
                uiText(Res.string.email_check_failed, uiText(error.reason.textRes()))
            }

            report.cancelled -> {
                uiText(Res.string.email_check_cancelled)
            }

            report.importedDocIds.isNotEmpty() -> {
                null
            }

            else -> {
                uiText(
                    Res.string.email_check_report,
                    report.messagesSeen,
                    report.imported,
                    report.duplicates,
                    report.skipped,
                )
            }
        }
    }
}
