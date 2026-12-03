package dev.npn.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The command's row of docs/CLI_MODE.md, "The locks", one look at a time. */
class ReachRuleTest {
    private fun ReachRule.after(vararg found: HostLook): List<Step> = found.map { next(it) }

    @Test
    fun aFreeLibraryStartsTheAppInTheBackgroundOnce() {
        val rule = ReachRule(canLaunch = true)
        assertEquals(Step.Launch, rule.next(HostLook.FREE))
        assertTrue(rule.launched)
        assertEquals(Step.Wait, rule.next(HostLook.STARTED_RUNNING))
        // Free again: the one it started ended before it answered.
        assertEquals(Step.RunHere, rule.next(HostLook.FREE))
    }

    @Test
    fun anInstallThatCannotStartOneRunsTheCommandItself() {
        assertEquals(Step.RunHere, ReachRule(canLaunch = false).next(HostLook.FREE))
        assertEquals(Step.RunHere, ReachRule(canLaunch = true).next(HostLook.NO_HOST))
        assertEquals(Step.RunHere, ReachRule(canLaunch = true).next(HostLook.UNSUPPORTED))
    }

    @Test
    fun anotherCommandsLibraryIsWaitedForByTheCommandsOwnProcess() {
        assertEquals(Step.RunHere, ReachRule(canLaunch = true).next(HostLook.COMMAND))
    }

    @Test
    fun theAppInTheBackgroundOrOneBeingStartedIsWaitedFor() {
        val rule = ReachRule(canLaunch = true)
        assertEquals(
            List(4) { Step.Wait },
            rule.after(HostLook.HEADLESS, HostLook.STARTING, HostLook.UNNAMED, HostLook.STARTED_RUNNING),
        )
    }

    @Test
    fun anOpenAppThatDoesNotAnswerIsGivenTenSeconds() {
        val rule = ReachRule(canLaunch = true)
        val looks = ReachRule.APP_LOOKS
        assertEquals(List(looks - 1) { Step.Wait }, rule.after(*Array(looks - 1) { HostLook.APP }))
        // Then the command's own process says the app has the library (exit 9).
        assertEquals(Step.RunHere, rule.next(HostLook.APP))
    }

    @Test
    fun aHostRunningAsManyCommandsAsItRunsIsWaitedForNotToldToClose() {
        val rule = ReachRule(canLaunch = true)
        // Longer than an unanswering app is given: a full app answers once a command ends.
        repeat(ReachRule.APP_LOOKS * 3) { assertEquals(Step.Wait, rule.next(HostLook.HOST_BUSY)) }
    }

    @Test
    fun aCommandWaitsForAHostOnlySoLong() {
        val looks = (ReachRule.REACH_WAIT / SingleInstance.LOOK).toInt()
        val busy = ReachRule(canLaunch = true)
        repeat(looks) { assertEquals(Step.Wait, busy.next(HostLook.HOST_BUSY)) }
        assertEquals(Exit.BUSY, assertIs<Step.GiveUp>(busy.next(HostLook.HOST_BUSY)).exit)
        val silent = ReachRule(canLaunch = true)
        repeat(looks) { assertEquals(Step.Wait, silent.next(HostLook.HEADLESS)) }
        assertEquals(Exit.FAILED, assertIs<Step.GiveUp>(silent.next(HostLook.HEADLESS)).exit)
    }
}
