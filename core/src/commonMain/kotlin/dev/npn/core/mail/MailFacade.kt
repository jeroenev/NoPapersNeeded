package dev.npn.core.mail

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Importing attachments from one IMAP account, desktop only. The account itself is library data in
 * the journal; the password lives in the OS secret store, and the read cursor and this device's own
 * choices in `device.db`.
 *
 * A check never throws for an expected failure: a missing password, an unreachable server or a
 * refused post-action come back in the [MailCheckReport] as a [MailFailureReason].
 * Saving an account can fail to reach the secret store, which is its own typed outcome.
 */
interface MailFacade {
    /** The one account, whether a password is saved, and the last check's state. */
    val state: StateFlow<MailState>

    /**
     * Save the account, and the password when [password] is non-blank; a null or blank password
     * leaves the saved one alone ([clearPassword] removes it). The account is saved before a
     * secret-store failure is reported, so it remains visible and can be corrected. [device] is
     * what this device decides for itself: never synced.
     */
    suspend fun saveAccount(
        account: MailAccount,
        password: String?,
        device: MailDeviceChoices,
    ): MailSaveOutcome

    /** Remove the saved password from the OS secret store; the account stays configured otherwise. */
    suspend fun clearPassword(): MailSaveOutcome

    /**
     * Look in the OS secret store whether this device has the account's password, for the settings
     * pane, which asks when it opens. Nothing else reads the store while this device does not check
     * the account, so a locked keyring is not unlocked at every start for a feature that is off.
     */
    suspend fun lookUpPassword()

    /**
     * Connect with the account (and the password saved for its server and username unless
     * [password] is given) and change nothing. [allowPlain] is this device's opt-in to an
     * unencrypted login, as the form holds it.
     */
    suspend fun testConnection(
        account: MailAccount,
        password: String?,
        allowPlain: Boolean,
    ): MailTestOutcome

    /**
     * Check now, regardless of the enabled switch, the poll interval or a refused password, and
     * read until the folder is exhausted. The check outlives a caller that stops waiting;
     * [cancelCheck] stops it.
     */
    suspend fun checkNow(): MailCheckReport

    /**
     * Check now, first reading again the emails earlier checks passed over and left in the mailbox
     * ([MailState.passedOver]).
     */
    suspend fun retryPassedOver(): MailCheckReport

    /**
     * Ask the running check, a poll or a Check now, to stop after the message in hand. Everything
     * it handled stays handled and the cursor keeps its place, so the next check goes on from
     * there. Does nothing while no check runs.
     */
    fun cancelCheck()

    /** The documents each check imported, one event per check that imported any. */
    val importedDocuments: Flow<List<String>>
}
