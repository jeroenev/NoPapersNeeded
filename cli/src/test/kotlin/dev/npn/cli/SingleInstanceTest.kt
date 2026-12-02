package dev.npn.cli

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingleInstanceTest {
    @Test
    fun aLockWhoseHolderHasNotWrittenItsNameNamesNone() {
        val lockFile = Files.createTempDirectory("npn-instance").resolve("instance.lock")
        Files.writeString(lockFile, "")
        assertEquals(null, SingleInstance.holder(lockFile))
        Files.writeString(lockFile, "COMMAND")
        assertEquals(SingleInstance.Holder.COMMAND, SingleInstance.holder(lockFile))
        Files.writeString(lockFile, "something else")
        assertEquals(SingleInstance.Holder.APP, SingleInstance.holder(lockFile))
    }

    @Test
    fun aSecondProcessFindsTheLockTaken() {
        val lockFile = Files.createTempDirectory("npn-instance").resolve("instance.lock")
        // This test JVM plays the running app; a lock is per process, so the second one must be
        // a process of its own.
        assertTrue(SingleInstance.claim(lockFile) {})

        val second =
            ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                SecondInstance::class.java.name,
                lockFile.toString(),
            ).redirectErrorStream(true).start()
        assertTrue(second.waitFor(60, TimeUnit.SECONDS), "second instance did not finish")

        assertEquals(
            "taken",
            second.inputStream
                .bufferedReader()
                .readText()
                .trim(),
        )
    }
}

/** The rules every process that wants the library decides by, in one process. */
class LockRulesTest {
    private val dir = Files.createTempDirectory("npn-locks")
    private val lockFile = dir.resolve("instance.lock")

    @AfterTest
    fun cleanUp() {
        SingleInstance.release()
        dir.toFile().deleteRecursively()
    }

    @Test
    fun aReleasedLockNamesNobody() {
        assertTrue(SingleInstance.claim(lockFile, SingleInstance.Holder.HEADLESS) {})
        assertEquals(SingleInstance.Holder.HEADLESS, SingleInstance.holder(lockFile))
        SingleInstance.release()
        // A name left behind would be read as the holder by the next process whose claim fails.
        assertEquals(null, SingleInstance.holder(lockFile))
    }

    @Test
    fun anUnnamedHolderIsTakenForAnAppOnlyAfterSeveralLooks() {
        assertTrue(SingleInstance.claim(lockFile, SingleInstance.Holder.COMMAND) {})
        // Through the process's one channel: closing another would drop the lock.
        LockFiles.write(lockFile, "")
        val watch = LockWatch(lockFile, SingleInstance.Holder.APP) {}
        repeat(SingleInstance.UNNAMED_LOOKS - 1) { assertEquals(LockWatch.Seen.Unnamed, watch.look()) }
        assertEquals(LockWatch.Seen.HeldBy(SingleInstance.Holder.APP), watch.look())

        LockFiles.write(lockFile, "HEADLESS")
        assertEquals(LockWatch.Seen.HeldBy(SingleInstance.Holder.HEADLESS), watch.look())
        SingleInstance.release()
        assertEquals(LockWatch.Seen.Claimed, watch.look())
    }

    @Test
    fun theStartLockHasOneHolderAtATime() {
        val file = dir.resolve("start.lock")
        StartLock(file).use { first ->
            StartLock(file).use { second ->
                assertEquals(StartLock.Take.TAKEN, first.take())
                assertEquals(StartLock.Take.TAKEN, first.take())
                assertEquals(StartLock.Take.BUSY, second.take())
                first.release()
                assertEquals(StartLock.Take.TAKEN, second.take())
                assertFalse(first.held)
            }
        }
    }
}

/**
 * The locks as other processes hold them: each test runs [LockHolder] as a process of its own,
 * which holds a lock until the test closes its stdin.
 */
class LockProcessTest {
    private val dir = Files.createTempDirectory("npn-locks")
    private val paths = CliPaths(dir.resolve("data"), dir.resolve("settings.properties"))

    @AfterTest
    fun cleanUp() {
        SingleInstance.release()
        dir.toFile().deleteRecursively()
    }

    /** [LockHolder] holding [what], once it says so. */
    private fun holding(what: String): Process {
        val process =
            ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                LockHolder::class.java.name,
                what,
                paths.dataDir.toString(),
            ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val said = process.inputStream.bufferedReader().readLine()
        assertEquals("held", said)
        return process
    }

    private fun Process.end() {
        outputStream.close()
        assertTrue(waitFor(60, TimeUnit.SECONDS), "the holder did not end")
    }

    @Test
    fun theStartLockAnotherProcessHoldsIsBusyUntilItEnds() {
        val holder = holding("start")
        StartLock(paths.startLock).use { lock ->
            assertEquals(StartLock.Take.BUSY, lock.take())
            holder.end()
            assertEquals(StartLock.Take.TAKEN, lock.take())
        }
    }

    @Test
    fun theAppWaitsForACommandAndThenTakesTheLibrary() {
        val holder = holding("command")
        AppStart(paths, log = {}, askForLibrary = { false }).use { app ->
            assertEquals(AppStart.Outcome.WAIT, app.look())
            holder.end()
            assertEquals(AppStart.Outcome.TAKEN, app.look())
        }
    }

    @Test
    fun theAppTakesAHolderThatNeverNamesItselfForAnApp() {
        val holder = holding("unnamed")
        try {
            AppStart(paths, log = {}, askForLibrary = { false }).use { app ->
                repeat(SingleInstance.UNNAMED_LOOKS - 1) { assertEquals(AppStart.Outcome.WAIT, app.look()) }
                assertEquals(AppStart.Outcome.APP, app.look())
            }
        } finally {
            holder.end()
        }
    }

    @Test
    fun anAppThatEndedLeavesNoNameBehind() {
        holding("app").end()
        assertEquals(null, SingleInstance.holder(paths.lockFile))
    }

    @Test
    fun readingTheHolderKeepsTheLockItsProcessHolds() {
        assertTrue(SingleInstance.claim(paths.lockFile, SingleInstance.Holder.HEADLESS) {})
        // Read where it is held, as a status would: on Linux, a second descriptor's close dropped it.
        repeat(3) { assertEquals(SingleInstance.Holder.HEADLESS, SingleInstance.holder(paths.lockFile)) }
        assertTrue(LockWatch(paths.lockFile, SingleInstance.Holder.APP) {}.look() is LockWatch.Seen.HeldBy)

        val second =
            ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                SecondInstance::class.java.name,
                paths.lockFile.toString(),
            ).redirectErrorStream(true).start()
        assertTrue(second.waitFor(60, TimeUnit.SECONDS))
        assertEquals(
            "taken",
            second.inputStream
                .bufferedReader()
                .readText()
                .trim(),
        )
    }
}

/**
 * Holds a lock in the data folder given until its stdin closes: `start` the start lock, `command`
 * the instance lock as a command, `unnamed` the instance lock with no holder's name, as an app
 * build from before names; `app` claims it as the app and ends at once, as an app that quits.
 */
object LockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val paths = CliPaths(Path.of(args[1]), Path.of(args[1], "settings.properties"))
        when (args[0]) {
            "start" -> check(StartLock(paths.startLock).take() == StartLock.Take.TAKEN)
            "command" -> check(SingleInstance.claim(paths.lockFile, SingleInstance.Holder.COMMAND) {})
            "unnamed" -> check(LockFiles.tryLock(paths.lockFile) != null)
            "app" -> check(SingleInstance.claim(paths.lockFile, SingleInstance.Holder.APP) {})
        }
        println("held")
        System.out.flush()
        if (args[0] != "app") System.`in`.read()
    }
}

/** Entry point of the second process in [SingleInstanceTest]. */
object SecondInstance {
    @JvmStatic
    fun main(args: Array<String>) {
        println(if (SingleInstance.claim(Path.of(args.single())) {}) "claimed" else "taken")
    }
}
