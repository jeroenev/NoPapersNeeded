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
        Files.writeString(lockFile, "")
        val watch = LockWatch(lockFile, SingleInstance.Holder.APP) {}
        repeat(SingleInstance.UNNAMED_LOOKS - 1) { assertEquals(LockWatch.Seen.Unnamed, watch.look()) }
        assertEquals(LockWatch.Seen.HeldBy(SingleInstance.Holder.APP), watch.look())

        Files.writeString(lockFile, "HEADLESS")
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

/** Entry point of the second process in [SingleInstanceTest]. */
object SecondInstance {
    @JvmStatic
    fun main(args: Array<String>) {
        println(if (SingleInstance.claim(Path.of(args.single())) {}) "claimed" else "taken")
    }
}
