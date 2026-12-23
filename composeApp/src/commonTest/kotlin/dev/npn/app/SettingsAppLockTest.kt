package dev.npn.app

import dev.npn.app.ui.settings.LockChange
import dev.npn.app.ui.settings.SecurityDialog
import dev.npn.core.security.AppLock
import dev.npn.core.security.AppLockSettings
import dev.npn.core.security.LockCrypto
import dev.npn.core.security.LockTimeout
import dev.npn.core.security.UnlockResult
import dev.npn.core.settings.CliAccess
import dev.npn.core.util.MonotonicClock
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * Whoever picks up the unlocked app must not be able to turn the lock off or replace its PIN:
 * Settings changes a lock that is on only after the current PIN (or the device's own unlock).
 */
class SettingsAppLockTest : FakeSessionTest() {
    private val pin = "2468"
    private val credential =
        LockCrypto.create(pin, iterations = LockCrypto.MIN_ITERATIONS, salt = ByteArray(LockCrypto.SALT_BYTES))
    private val lockSettings =
        AppLockSettings(enabled = true, timeout = LockTimeout.FIVE_MINUTES, credential = credential)

    init {
        settings.updateSettings { it.copy(appLock = lockSettings) }
    }

    private val lock =
        AppLock(lockSettings, MonotonicClock { 0L }).also { it.unlockWithSecret(pin) shouldBe UnlockResult.Success }

    private fun vm() = securitySettingsVm(settings, dispatcher, lock)

    @Test
    fun turningTheLockOffAsksForTheCurrentPin() =
        runTest(dispatcher) {
            val model = vm()

            model.setAppLockEnabled(false)
            advanceUntilIdle()
            settings.settings.value.appLock.enabled shouldBe true
            model.dialog.value shouldBe SecurityDialog.ConfirmCurrent(LockChange.TurnOff)

            model.confirmAppLockChange("1357")
            advanceUntilIdle()
            settings.settings.value.appLock.enabled shouldBe true
            model.check.value.outcome shouldBe UnlockResult.WrongSecret

            model.confirmAppLockChange(pin)
            advanceUntilIdle()
            settings.settings.value.appLock.enabled shouldBe false
            model.dialog.value shouldBe null
        }

    @Test
    fun aNewTimeoutWaitsForTheCurrentPin() =
        runTest(dispatcher) {
            val model = vm()

            model.setAppLockTimeout(LockTimeout.FIFTEEN_MINUTES)
            advanceUntilIdle()
            settings.settings.value.appLock.timeout shouldBe LockTimeout.FIVE_MINUTES

            model.confirmAppLockChange(pin)
            advanceUntilIdle()
            settings.settings.value.appLock.timeout shouldBe LockTimeout.FIFTEEN_MINUTES
        }

    @Test
    fun aNewPinIsTakenOnlyAfterTheCurrentOne() =
        runTest(dispatcher) {
            val model = vm()

            // Straight to the new PIN, as a dialog opened by other means would send it: refused.
            model.setAppLockPin("9999")
            advanceUntilIdle()
            settings.settings.value.appLock.credential shouldBe credential
            model.dialog.value shouldBe SecurityDialog.ConfirmCurrent(LockChange.ChangePin)

            model.confirmAppLockChange(pin)
            advanceUntilIdle()
            model.dialog.value shouldBe SecurityDialog.ChangePin
            model.setAppLockPin("9999")
            advanceUntilIdle()

            val saved = settings.settings.value.appLock
            LockCrypto.verify("9999", checkNotNull(saved.credential)) shouldBe true
            saved.numeric shouldBe true
            model.dialog.value shouldBe null
        }

    @Test
    fun theDevicesOwnUnlockConfirmsAChange() =
        runTest(dispatcher) {
            val model = vm()

            model.setAppLockEnabled(false)
            model.confirmAppLockChangeWithDevice()
            advanceUntilIdle()

            settings.settings.value.appLock.enabled shouldBe false
        }

    @Test
    fun wrongPinsInSettingsCountAgainstTheLocksBackoff() =
        runTest(dispatcher) {
            val model = vm()
            model.setAppLockEnabled(false)

            repeat(4) {
                model.confirmAppLockChange("1357")
                advanceUntilIdle()
            }
            model.confirmAppLockChange(pin)
            advanceUntilIdle()

            model.check.value.outcome
                .shouldBeInstanceOf<UnlockResult.TooManyAttempts>()
            settings.settings.value.appLock.enabled shouldBe true
            lock.state.value.failedAttempts shouldBe 4
        }

    @Test
    fun moreCommandLineAccessWaitsForTheCurrentPinAndLessDoesNot() =
        runTest(dispatcher) {
            val model = vm()

            model.setCliAccess(CliAccess.READ_WRITE)
            advanceUntilIdle()
            settings.settings.value.cliAccess shouldBe CliAccess.OFF
            model.dialog.value shouldBe
                SecurityDialog.ConfirmCurrent(LockChange.CommandLine(CliAccess.READ_WRITE))

            model.confirmAppLockChange(pin)
            advanceUntilIdle()
            settings.settings.value.cliAccess shouldBe CliAccess.READ_WRITE
            model.dialog.value shouldBe null

            // Taking access away asks for nothing.
            model.setCliAccess(CliAccess.READ_ONLY)
            advanceUntilIdle()
            settings.settings.value.cliAccess shouldBe CliAccess.READ_ONLY
            model.dialog.value shouldBe null
        }

    @Test
    fun withoutALockCommandLineAccessIsSetAtOnce() =
        runTest(dispatcher) {
            val off = FakeSettingsRepository()
            val model = securitySettingsVm(off, dispatcher)

            model.setCliAccess(CliAccess.READ_ONLY)
            advanceUntilIdle()

            off.settings.value.cliAccess shouldBe CliAccess.READ_ONLY
            model.dialog.value shouldBe null
        }

    @Test
    fun lockNowLocks() =
        runTest(dispatcher) {
            vm().lockAppNow()

            lock.state.value.locked shouldBe true
        }

    @Test
    fun aDigitsOnlyPinOffersANumberPadAndAnyOtherDoesNot() =
        runTest(dispatcher) {
            val off = FakeSettingsRepository()
            val model = securitySettingsVm(off, dispatcher)

            model.setAppLockPin("abcd")
            advanceUntilIdle()

            off.settings.value.appLock.enabled shouldBe true
            off.settings.value.appLock.numeric shouldBe false
        }
}
