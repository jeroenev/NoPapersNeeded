package dev.npn.app.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.uiState
import dev.npn.app.ui.common.uiText
import dev.npn.core.security.AppLock
import dev.npn.core.security.AppLockSettings
import dev.npn.core.security.LockCredential
import dev.npn.core.security.LockCrypto
import dev.npn.core.security.LockTimeout
import dev.npn.core.security.UnlockResult
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no_papers_needed.composeapp.generated.resources.*

/** The Security pane: the app lock, and what the command line may do on this device. */
internal class SecuritySettingsViewModel(
    private val settings: SettingsRepository,
    /** The current secret is checked against it (and its backoff) before the lock is changed. */
    private val lock: AppLock,
    /** Keeps the open dialog for a restored process. */
    saved: SavedStateHandle = SavedStateHandle(),
    sink: MessageSink = MessageSink(),
    /**
     * Make the salted hash a new app-lock secret is stored as. Injected so a test need not pay the
     * production PBKDF2 cost; production always uses [LockCrypto.create].
     */
    private val createLockCredential: (String) -> LockCredential = { LockCrypto.create(it) },
    /** Where the slow hash runs, never the main thread. */
    private val lockDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : MessagesViewModel(newViewModelScope(), sink) {
    /** This device's settings, for the lock and the command line's access. */
    val snapshot: StateFlow<SettingsSnapshot> = settings.settings

    /** The app-lock set-or-change dialog, kept through recreation as the field dialog is. */
    private val dialogState = saved.uiState<SecurityDialog?>(SECURITY_DIALOG_KEY, null)
    val dialog: StateFlow<SecurityDialog?> = dialogState.flow

    /** The current secret's check, while [dialog] asks for it. */
    private val checkState = MutableStateFlow(SecurityCheck())
    val check: StateFlow<SecurityCheck> = checkState.asStateFlow()

    /**
     * The current secret was confirmed for a new one, so the next [setAppLockPin] may replace it.
     * Never saved: a restored process asks again.
     */
    private var pinChangeConfirmed = false

    /** Open the app-lock dialog, or close the open one with null. */
    fun openSecurityDialog(dialog: SecurityDialog?) {
        if (dialog != SecurityDialog.ChangePin) pinChangeConfirmed = false
        checkState.value = SecurityCheck()
        dialogState.set(dialog)
    }

    /**
     * Turn the app lock on (which opens its PIN dialog) or off (once the current PIN is confirmed,
     * [confirmAppLockChange]). Off drops the stored hash; the library folder itself is never
     * encrypted, so this changes only how the app opens.
     */
    fun setAppLockEnabled(enabled: Boolean) {
        if (enabled) {
            openSecurityDialog(SecurityDialog.SetPin)
        } else {
            requestLockChange(LockChange.TurnOff)
        }
    }

    /**
     * Choose how long the app may stay in the background before it locks again, once the current
     * PIN is confirmed.
     */
    fun setAppLockTimeout(timeout: LockTimeout) = requestLockChange(LockChange.Timeout(timeout))

    /** Pick a new PIN for the lock that is on, once the current one is confirmed. */
    fun changeAppLockPin() = requestLockChange(LockChange.ChangePin)

    /**
     * Store [pin]'s salted hash and enable the lock; the secret itself is never persisted. Replacing
     * the PIN of a lock that is on needs the current one confirmed first ([changeAppLockPin]).
     */
    fun setAppLockPin(pin: String) {
        if (pin.length < MIN_APP_LOCK_SECRET_LENGTH) {
            message(uiText(Res.string.security_pin_too_short))
            return
        }
        // A lock that is on takes a new secret only from someone who just gave the current one.
        if (settings.settings.value.appLock.enabled && !pinChangeConfirmed) {
            requestLockChange(LockChange.ChangePin)
            return
        }
        viewModelScope.launch {
            val saved =
                reporting(Res.string.common_save_setting_failed) {
                    // PBKDF2 is deliberately slow; hashing on the main thread would freeze the dialog.
                    // The hashing is inside the report so a rejected input cannot escape as a crash.
                    val credential = withContext(lockDispatcher) { createLockCredential(pin) }
                    val numeric = AppLockSettings.isNumeric(pin)
                    settings.edit {
                        it.copy(appLock = it.appLock.copy(enabled = true, credential = credential, numeric = numeric))
                    }
                }
            if (saved) openSecurityDialog(null)
        }
    }

    /**
     * Check [secret] as the current PIN for the change the open confirmation asks about, and make
     * the change when it matches. Wrong PINs count against the lock's backoff, as on the lock screen.
     */
    fun confirmAppLockChange(secret: String) {
        val change = (dialog.value as? SecurityDialog.ConfirmCurrent)?.change ?: return
        if (secret.isEmpty() || checkState.value.checking) return
        checkState.value = SecurityCheck(checking = true)
        viewModelScope.launch {
            // The same check, and the same count of wrong secrets, as the lock screen's.
            val result = withContext(lockDispatcher) { lock.unlockWithSecret(secret) }
            // Only a matching secret confirms; a lock that reads as off here is the setting still
            // on its way to it, not a reason to skip the check.
            if (result == UnlockResult.Success) {
                lockChangeConfirmed(change)
            } else {
                checkState.value = SecurityCheck(outcome = result)
            }
        }
    }

    /** The device's own unlock (biometrics or screen lock) proved the user: make the change. */
    fun confirmAppLockChangeWithDevice() {
        val change = (dialog.value as? SecurityDialog.ConfirmCurrent)?.change ?: return
        lock.unlockWithSystem()
        lockChangeConfirmed(change)
    }

    /** Lock the app now; it asks for the PIN to come back. */
    fun lockAppNow() = lock.lockNow()

    /**
     * What the command line may do on this device. More access than now asks for the current PIN
     * first while the app lock is on, as changing the lock does; less never asks.
     */
    fun setCliAccess(access: CliAccess) {
        if (access.exceeds(settings.settings.value.cliAccess)) {
            requestLockChange(LockChange.CommandLine(access))
        } else {
            saveCliAccess(access)
        }
    }

    private fun saveCliAccess(access: CliAccess) =
        launchReporting(Res.string.common_save_setting_failed) { settings.edit { it.copy(cliAccess = access) } }

    /** Ask for the current secret before [change]; a lock that is off has none to ask for. */
    private fun requestLockChange(change: LockChange) {
        if (settings.settings.value.appLock.enabled) {
            openSecurityDialog(SecurityDialog.ConfirmCurrent(change))
        } else {
            lockChangeConfirmed(change)
        }
    }

    private fun lockChangeConfirmed(change: LockChange) {
        when (change) {
            LockChange.ChangePin -> {
                openSecurityDialog(SecurityDialog.ChangePin)
                pinChangeConfirmed = true
            }

            LockChange.TurnOff -> {
                openSecurityDialog(null)
                launchReporting(Res.string.common_save_setting_failed) {
                    settings.edit { it.copy(appLock = it.appLock.copy(enabled = false, credential = null)) }
                }
            }

            is LockChange.Timeout -> {
                openSecurityDialog(null)
                launchReporting(Res.string.common_save_setting_failed) {
                    settings.edit { it.copy(appLock = it.appLock.copy(timeout = change.timeout)) }
                }
            }

            is LockChange.CommandLine -> {
                openSecurityDialog(null)
                saveCliAccess(change.access)
            }
        }
    }

    private companion object {
        const val SECURITY_DIALOG_KEY = "settings.securityDialog"
    }
}
