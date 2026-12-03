package dev.npn.cli

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The two locks, held in this process. */
class LocksTest {
    private val dir = Files.createTempDirectory("npn-locks")
    private val lockFile = dir.resolve("instance.lock")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun aSecondProcessFindsTheLockTaken() {
        // A lock is per process, so the second one must be a process of its own.
        val lock = ProcessLock(lockFile)
        assertEquals(ProcessLock.Claim.TAKEN, lock.claim())
        try {
            // Claimed again where it is held, as a holder that looks again does: still this one's.
            assertEquals(ProcessLock.Claim.TAKEN, lock.claim())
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
                "HELD",
                second.inputStream
                    .bufferedReader()
                    .readText()
                    .trim(),
            )
        } finally {
            lock.release()
        }
    }

    @Test
    fun eachHolderInOneProcessIsItsOwn() {
        val first = ProcessLock(lockFile)
        val second = ProcessLock(lockFile)
        assertEquals(ProcessLock.Claim.TAKEN, first.claim())
        assertEquals(ProcessLock.Claim.HELD, second.claim())
        first.release()
        assertFalse(first.held)
        assertEquals(ProcessLock.Claim.TAKEN, second.claim())
        second.release()
    }

    @Test
    fun theStartLockHasOneHolderAtATime() {
        val file = dir.resolve("start.lock")
        ProcessLock(file).use { first ->
            ProcessLock(file).use { second ->
                assertEquals(ProcessLock.Claim.TAKEN, first.claim())
                assertEquals(ProcessLock.Claim.TAKEN, first.claim())
                assertEquals(ProcessLock.Claim.HELD, second.claim())
                first.release()
                assertEquals(ProcessLock.Claim.TAKEN, second.claim())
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
        ProcessLock(paths.startLock).use { lock ->
            assertEquals(ProcessLock.Claim.HELD, lock.claim())
            holder.end()
            assertEquals(ProcessLock.Claim.TAKEN, lock.claim())
        }
    }

    @Test
    fun theAppWaitsWhileACommandStartsTheAppInTheBackgroundThenTakesTheLibrary() {
        val holder = holding("start")
        AppStart(paths, log = {}, askForLibrary = { error("Nothing holds the library") }).use { app ->
            assertEquals(AppStart.Outcome.WAIT, app.look())
            holder.end()
            assertEquals(AppStart.Outcome.TAKEN, app.look())
            app.lock.release()
        }
    }

    @Test
    fun theAppWaitsForTheAppInTheBackgroundToHandTheLibraryOver() {
        val holder = holding("instance")
        var asked = 0
        AppStart(paths, log = {}, askForLibrary = { Holder.HEADLESS.also { asked++ } }).use { app ->
            repeat(AppStart.UNANSWERED_LOOKS * 2) { assertEquals(AppStart.Outcome.WAIT, app.look()) }
            holder.end()
            assertEquals(AppStart.Outcome.TAKEN, app.look())
            app.lock.release()
        }
        assertEquals(AppStart.UNANSWERED_LOOKS * 2, asked)
    }

    @Test
    fun anAppThatAnswersKeepsTheLibrary() {
        val holder = holding("instance")
        try {
            AppStart(paths, log = {}, askForLibrary = { Holder.APP }).use { app ->
                assertEquals(AppStart.Outcome.APP, app.look())
            }
        } finally {
            holder.end()
        }
    }

    @Test
    fun aHolderNobodyAnswersForIsTakenForAnAppAfterSeveralLooks() {
        // An app whose command line is off, or of a build from before it: it does not listen.
        val holder = holding("instance")
        try {
            AppStart(paths, log = {}).use { app ->
                repeat(AppStart.UNANSWERED_LOOKS - 1) { assertEquals(AppStart.Outcome.WAIT, app.look()) }
                assertEquals(AppStart.Outcome.APP, app.look())
            }
        } finally {
            holder.end()
        }
    }
}

/**
 * Holds a lock in the data folder given until its stdin closes: `start` the start lock, `instance`
 * the instance lock, as a process that has the library and does not listen.
 */
object LockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val paths = CliPaths(Path.of(args[1]), Path.of(args[1], "settings.properties"))
        when (args[0]) {
            "start" -> check(ProcessLock(paths.startLock).claim() == ProcessLock.Claim.TAKEN)
            "instance" -> check(ProcessLock(paths.lockFile).claim() == ProcessLock.Claim.TAKEN)
        }
        println("held")
        System.out.flush()
        System.`in`.read()
    }
}

/** Entry point of the second process in [LocksTest]. */
object SecondInstance {
    @JvmStatic
    fun main(args: Array<String>) {
        println(ProcessLock(Path.of(args.single())).claim())
    }
}
