package dev.npn.app.platform

import dev.npn.core.security.AppLock
import dev.npn.core.security.AppLockSettings
import dev.npn.core.security.LockCrypto
import dev.npn.core.security.LockTimeout
import dev.npn.core.security.UnlockResult
import dev.npn.core.util.MonotonicClock
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The activity lifecycle as the app lock reads it ([LockLifecycle]), against a real [AppLock]. */
class LockBackgroundDecisionTest {
    private val secret = "2468"
    private var now = 1_000_000L
    private val clock = MonotonicClock { now }

    private fun unlocked(timeout: LockTimeout): Pair<AppLock, LockLifecycle> {
        val credential =
            LockCrypto.create(secret, iterations = LockCrypto.MIN_ITERATIONS, salt = ByteArray(LockCrypto.SALT_BYTES))
        val lock = AppLock(AppLockSettings(enabled = true, timeout = timeout, credential = credential), clock)
        lock.unlockWithSecret(secret) shouldBe UnlockResult.Success
        return lock to LockLifecycle(lock)
    }

    private fun LockLifecycle.leave(
        handoff: Boolean = false,
        finishing: Boolean = false,
        screenOn: Boolean = true,
    ) = onStop(changingConfigurations = false, finishing = finishing, screenOn = screenOn, handoff = handoff)

    private fun advanceMinutes(minutes: Int) {
        now += minutes * 60_000L
    }

    /** Whether a return locks, by how the activity was left and how long it was away. */
    @Test
    fun aReturnLocksAsTheWayOfLeavingSays() {
        val cases =
            listOf(
                Case("back without a leave hint locks on return", locked = true) { leave(finishing = true) },
                Case("a quick handoff does not lock", locked = false) {
                    leave(handoff = true)
                    advanceMinutes(1)
                },
                // The share sheet stops the activity; the user goes Home from it and comes back hours later.
                Case("a handoff, then Home, then a return hours later locks", locked = true) {
                    leave(handoff = true)
                    advanceMinutes(4 * 60)
                },
                Case("the screen going off from the picker locks on return", locked = true) {
                    leave(handoff = true)
                    onScreenOff()
                    advanceMinutes(1)
                },
                Case("finishing overrides a handoff", locked = true) { leave(handoff = true, finishing = true) },
                Case("the screen off overrides a handoff", locked = true) { leave(handoff = true, screenOn = false) },
                Case("a recreated activity is not leaving", locked = false) {
                    onStop(changingConfigurations = true, finishing = true, screenOn = false, handoff = false)
                    advanceMinutes(1)
                },
            )
        for (case in cases) {
            val (lock, lifecycle) = unlocked(LockTimeout.IMMEDIATELY)
            lifecycle.(case.away)()
            lifecycle.onStart()
            withClue(case.name) { lock.state.value.locked shouldBe case.locked }
        }
    }

    private class Case(
        val name: String,
        val locked: Boolean,
        val away: LockLifecycle.() -> Unit,
    )

    @Test
    fun aHandoffNeverShortensALongerTimeout() {
        val (lock, lifecycle) = unlocked(LockTimeout.FIFTEEN_MINUTES)

        lifecycle.leave(handoff = true)
        advanceMinutes(10)
        lifecycle.onStart()
        lock.state.value.locked shouldBe false

        lifecycle.leave(handoff = true)
        advanceMinutes(15)
        lifecycle.onStart()
        lock.state.value.locked shouldBe true
    }

    @Test
    fun handoffIsConsumedAndCanBeClearedAfterFailure() {
        LockActivityHandoff.clear()
        LockActivityHandoff.started()
        assertTrue(LockActivityHandoff.consume())
        assertFalse(LockActivityHandoff.consume())
        LockActivityHandoff.started()
        LockActivityHandoff.clear()
        assertFalse(LockActivityHandoff.consume())
    }
}
