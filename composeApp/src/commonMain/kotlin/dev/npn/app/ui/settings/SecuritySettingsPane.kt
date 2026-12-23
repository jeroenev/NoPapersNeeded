package dev.npn.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.npn.app.platform.LocalAppLockAuthenticator
import dev.npn.app.platform.appLockRecoveryFile
import dev.npn.app.platform.commandLineInvocation
import dev.npn.app.platform.usesOnScreenKeyboard
import dev.npn.app.ui.common.ConfirmDialog
import dev.npn.app.ui.common.Dropdown
import dev.npn.app.ui.common.FocusOnEntry
import dev.npn.app.ui.common.HelpText
import dev.npn.app.ui.common.SettingsSection
import dev.npn.app.ui.common.SwitchRow
import dev.npn.app.ui.lock.ErrorText
import dev.npn.app.ui.lock.secretKeyboard
import dev.npn.core.security.LockTimeout
import dev.npn.core.security.UnlockResult
import dev.npn.core.settings.CliAccess
import no_papers_needed.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/** The shortest unlock secret accepted; long enough to stop a shoulder-surfed guess from working. */
internal const val MIN_APP_LOCK_SECRET_LENGTH = 4

/**
 * The app lock's settings. It is access control, not encryption: the copy says so in as many words,
 * so nobody mistakes it for protecting the library folder itself.
 */
@Composable
internal fun SecuritySettingsPane(
    host: SettingsPaneHost,
    vm: SecuritySettingsViewModel =
        viewModel {
            SecuritySettingsViewModel(host.settings, host.appLock, createSavedStateHandle(), host.screen.sink)
        },
) {
    val snapshot by vm.snapshot.collectAsStateWithLifecycle()
    val openDialog by vm.dialog.collectAsStateWithLifecycle()
    val check by vm.check.collectAsStateWithLifecycle()
    val lock = snapshot.appLock
    val deviceAuth = LocalAppLockAuthenticator.current
    val deviceAuthAvailable = remember(deviceAuth) { deviceAuth?.isAvailable() == true }
    val recoveryFile = appLockRecoveryFile()
    val confirmTitle = stringResource(Res.string.security_confirm_current_title)
    val deviceSubtitle = stringResource(Res.string.security_device_prompt_subtitle)

    SettingsSection(title = stringResource(Res.string.security_title)) {
        SwitchRow(
            label = stringResource(Res.string.security_app_lock),
            help = stringResource(Res.string.security_app_lock_help),
            checked = lock.enabled,
            onCheckedChange = { enabled ->
                if (enabled) {
                    vm.openSecurityDialog(SecurityDialog.SetPin)
                } else {
                    vm.setAppLockEnabled(false)
                }
            },
        )
        if (lock.enabled) {
            SettingsActionRow(
                label = stringResource(Res.string.security_lock_now),
                onClick = vm::lockAppNow,
            )
            SettingsActionRow(
                label = stringResource(Res.string.security_change_pin),
                onClick = vm::changeAppLockPin,
            )
            Dropdown(
                selected = lockTimeoutLabel(lock.timeout),
                options = LockTimeout.choices,
                optionLabel = { lockTimeoutLabel(it) },
                label = stringResource(Res.string.security_lock_after),
                onSelect = vm::setAppLockTimeout,
            )
            if (deviceAuthAvailable) HelpText(stringResource(Res.string.security_device_help))
        }
        HelpText(stringResource(Res.string.security_not_encrypted))
    }

    commandLineInvocation()?.let { invocation ->
        CommandLineSection(
            access = snapshot.cliAccess,
            invocation = invocation,
            onAccess = vm::setCliAccess,
        )
    }

    SettingsSection(title = stringResource(Res.string.security_recovery_title)) {
        HelpText(
            if (recoveryFile != null) {
                stringResource(Res.string.security_recovery_desktop, recoveryFile)
            } else {
                stringResource(Res.string.security_recovery_android)
            },
        )
    }

    when (val dialog = openDialog) {
        null -> {}

        is SecurityDialog.ConfirmCurrent -> {
            CurrentSecretDialog(
                help =
                    stringResource(
                        if (dialog.change is LockChange.CommandLine) {
                            Res.string.security_cli_confirm_help
                        } else {
                            Res.string.security_confirm_current_help
                        },
                    ),
                numeric = lock.numeric,
                check = check,
                deviceAuthAvailable = deviceAuthAvailable,
                onConfirm = vm::confirmAppLockChange,
                onDevice = {
                    deviceAuth?.authenticate(title = confirmTitle, subtitle = deviceSubtitle) { proved ->
                        if (proved) vm.confirmAppLockChangeWithDevice()
                    }
                },
                onDismiss = { vm.openSecurityDialog(null) },
            )
        }

        SecurityDialog.SetPin, SecurityDialog.ChangePin -> {
            SecurityDialogContent(
                dialog = dialog,
                onDismiss = { vm.openSecurityDialog(null) },
                onSave = vm::setAppLockPin,
            )
        }
    }
}

/**
 * Asks for the current secret before the lock is changed, or for the device's own unlock where it
 * has one. Its buffer is plain [remember]: a secret never goes in saved state.
 */
@Composable
internal fun CurrentSecretDialog(
    help: String,
    numeric: Boolean,
    check: SecurityCheck,
    deviceAuthAvailable: Boolean,
    onConfirm: (String) -> Unit,
    onDevice: () -> Unit,
    onDismiss: () -> Unit,
) {
    var secret by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    FocusOnEntry(focus)
    // Each try starts from an empty field, as on the lock screen.
    val submit = {
        if (secret.isNotEmpty() && !check.checking) {
            onConfirm(secret)
            secret = ""
        }
    }
    val error =
        when (val outcome = check.outcome) {
            is UnlockResult.TooManyAttempts -> {
                stringResource(Res.string.security_too_many, ((outcome.remainingMillis + 999) / 1000).toInt())
            }

            UnlockResult.WrongSecret -> {
                stringResource(Res.string.security_wrong_pin)
            }

            UnlockResult.Success, UnlockResult.Disabled, null -> {
                null
            }
        }
    ConfirmDialog(
        title = stringResource(Res.string.security_confirm_current_title),
        onConfirm = submit,
        onDismiss = onDismiss,
        confirmLabel = stringResource(Res.string.common_confirm),
        confirmEnabled = secret.isNotEmpty() && !check.checking,
    ) {
        Column {
            HelpText(help)
            @Suppress("DEPRECATION") // Deprecated in Compose 1.13; moving to SecureTextField is #146.
            OutlinedTextField(
                value = secret,
                onValueChange = { secret = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text(stringResource(Res.string.security_pin)) },
                singleLine = true,
                // Read-only rather than disabled while checking, so it keeps the keyboard focus.
                readOnly = check.checking,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = secretKeyboard(numeric, ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                isError = error != null,
            )
            if (error != null) ErrorText(error)
            if (deviceAuthAvailable) {
                OutlinedButton(onClick = onDevice, enabled = !check.checking) {
                    Text(stringResource(Res.string.security_confirm_device))
                }
            }
        }
    }
}

/**
 * What the command line may do here: read, and on a second, confirmed switch, change. Only a desktop
 * has one; the line it is started with is this install's own.
 */
@Composable
private fun CommandLineSection(
    access: CliAccess,
    invocation: String,
    onAccess: (CliAccess) -> Unit,
) {
    var confirmWrite by remember { mutableStateOf(false) }
    SettingsSection(title = stringResource(Res.string.security_cli_title)) {
        SwitchRow(
            label = stringResource(Res.string.security_cli_access),
            help = stringResource(Res.string.security_cli_access_help, invocation),
            checked = access.enabled,
            onCheckedChange = { on -> onAccess(if (on) CliAccess.READ_ONLY else CliAccess.OFF) },
        )
        if (access.enabled) {
            SwitchRow(
                label = stringResource(Res.string.security_cli_write),
                help = stringResource(Res.string.security_cli_write_help),
                checked = access.writes,
                onCheckedChange = { on -> if (on) confirmWrite = true else onAccess(CliAccess.READ_ONLY) },
            )
            HelpText(stringResource(Res.string.security_cli_lock_note))
        }
    }
    if (confirmWrite) {
        ConfirmDialog(
            title = stringResource(Res.string.security_cli_write_confirm_title),
            message = stringResource(Res.string.security_cli_write_confirm),
            onConfirm = {
                confirmWrite = false
                onAccess(CliAccess.READ_WRITE)
            },
            onDismiss = { confirmWrite = false },
            confirmLabel = stringResource(Res.string.common_confirm),
        )
    }
}

@Composable
private fun lockTimeoutLabel(timeout: LockTimeout): String =
    when (timeout) {
        LockTimeout.IMMEDIATELY -> stringResource(Res.string.security_lock_immediately)
        LockTimeout.ONE_MINUTE -> stringResource(Res.string.security_lock_one_minute)
        LockTimeout.FIVE_MINUTES -> stringResource(Res.string.security_lock_five_minutes)
        LockTimeout.FIFTEEN_MINUTES -> stringResource(Res.string.security_lock_fifteen_minutes)
    }

/** The set-or-change-PIN dialog. Its buffer is plain [remember]: a secret never goes in saved state. */
@Composable
internal fun SecurityDialogContent(
    dialog: SecurityDialog,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    /** Offer the switch between the number pad and a keyboard with letters; only an on-screen keyboard has one. */
    offerKeyboardChoice: Boolean = usesOnScreenKeyboard(),
) {
    // A PIN is digits by default, so the number pad comes up; letters stay allowed for a longer
    // secret, one tap away. Which keyboard is shown is no secret, so it is saved.
    var letters by rememberSaveable(dialog) { mutableStateOf(false) }
    val keyboard = secretKeyboard(numeric = !letters)
    var pin by remember(dialog) { mutableStateOf("") }
    var confirmation by remember(dialog) { mutableStateOf("") }
    var showErrors by rememberSaveable(dialog) { mutableStateOf(false) }

    val tooShort = showErrors && pin.length < MIN_APP_LOCK_SECRET_LENGTH
    val mismatch = showErrors && pin.length >= MIN_APP_LOCK_SECRET_LENGTH && pin != confirmation

    ConfirmDialog(
        title =
            stringResource(
                if (dialog == SecurityDialog.ChangePin) Res.string.security_change_pin else Res.string.security_set_pin,
            ),
        onConfirm = {
            if (pin.length < MIN_APP_LOCK_SECRET_LENGTH || pin != confirmation) {
                showErrors = true
            } else {
                onSave(pin)
            }
        },
        onDismiss = onDismiss,
        confirmLabel = stringResource(Res.string.common_save),
        confirmEnabled = pin.isNotEmpty() && confirmation.isNotEmpty(),
    ) {
        Column {
            @Suppress("DEPRECATION") // Deprecated in Compose 1.13; moving to SecureTextField is #146.
            OutlinedTextField(
                value = pin,
                onValueChange = {
                    pin = it
                    showErrors = false
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(Res.string.security_pin)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = keyboard,
                isError = tooShort,
            )
            if (tooShort) {
                Text(
                    stringResource(Res.string.security_pin_too_short),
                    color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                )
            }
            @Suppress("DEPRECATION") // Deprecated in Compose 1.13; moving to SecureTextField is #146.
            OutlinedTextField(
                value = confirmation,
                onValueChange = {
                    confirmation = it
                    showErrors = false
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(Res.string.security_pin_confirm)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = keyboard,
                isError = mismatch,
            )
            if (mismatch) {
                Text(
                    stringResource(Res.string.security_pin_mismatch),
                    color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                )
            }
            if (offerKeyboardChoice) {
                val switchTo =
                    if (letters) Res.string.security_pin_use_number_pad else Res.string.security_pin_use_letters
                TextButton(onClick = { letters = !letters }) { Text(stringResource(switchTo)) }
            }
        }
    }
}
