package dev.npn.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The command's row of docs/CLI_MODE.md, "The locks", one look at a time. */
class ReachRuleTest {
    private fun ReachRule.after(vararg found: HostLook): List<Step> = found.map { next(it) }

    private fun Step.exit() = assertIs<Step.GiveUp>(this).exit

    @Test
    fun aFreeLibraryStartsTheAppInTheBackgroundOnce() {
        val rule = ReachRule(canLaunch = true)
        assertEquals(Step.Launch, rule.next(HostLook.FREE))
        assertTrue(rule.launched)
        assertEquals(Step.Wait, rule.next(HostLook.STARTED_RUNNING))
        // Free again: the one it started ended before it answered, and its log says why.
        val ended = rule.next(HostLook.FREE)
        assertEquals(Exit.FAILED, ended.exit())
        assertEquals(ReachRule.ENDED_MESSAGE, assertIs<Step.GiveUp>(ended).message)
    }

    @Test
    fun aCommandNeverOpensTheLibraryItself() {
        // A build that cannot start the app in the background asks for the app.
        val noLauncher = ReachRule(canLaunch = false).next(HostLook.FREE)
        assertEquals(ReachRule.NO_LAUNCHER_MESSAGE, assertIs<Step.GiveUp>(noLauncher).message)
        // Nor where nothing can keep two processes apart.
        assertEquals(Exit.FAILED, ReachRule(canLaunch = true).next(HostLook.UNSUPPORTED).exit())
    }

    @Test
    fun theAppInTheBackgroundOrOneBeingStartedIsWaitedFor() {
        val rule = ReachRule(canLaunch = true)
        assertEquals(
            List(3) { Step.Wait },
            rule.after(HostLook.STARTING, HostLook.STARTED_RUNNING, HostLook.HOST_BUSY),
        )
    }

    @Test
    fun aLibraryHeldWithNobodyAnsweringIsGivenTenSeconds() {
        val rule = ReachRule(canLaunch = true)
        val looks = ReachRule.HELD_LOOKS
        assertEquals(List(looks - 1) { Step.Wait }, rule.after(*Array(looks - 1) { HostLook.HELD }))
        // Then it is an app whose command line is off.
        assertEquals(Exit.APP_RUNNING, rule.next(HostLook.HELD).exit())
    }

    @Test
    fun aHostRunningAsManyCommandsAsItRunsIsWaitedForNotToldToClose() {
        val rule = ReachRule(canLaunch = true)
        // Longer than a held library is given: a full host answers once a command ends.
        repeat(ReachRule.HELD_LOOKS * 3) { assertEquals(Step.Wait, rule.next(HostLook.HOST_BUSY)) }
    }

    @Test
    fun aCommandWaitsForAHostOnlySoLong() {
        val looks = (ReachRule.REACH_WAIT / InstanceLock.LOOK).toInt()
        val busy = ReachRule(canLaunch = true)
        repeat(looks) { assertEquals(Step.Wait, busy.next(HostLook.HOST_BUSY)) }
        assertEquals(Exit.BUSY, busy.next(HostLook.HOST_BUSY).exit())
        val starting = ReachRule(canLaunch = true)
        repeat(looks) { assertEquals(Step.Wait, starting.next(HostLook.STARTING)) }
        assertEquals(Exit.FAILED, starting.next(HostLook.STARTING).exit())
    }
}
