package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.CliInstall
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The app in the background as what it is outside the tests: a process of its own, which a command
 * starts and the app takes the library from, the locks between them held by separate processes.
 */
class BackgroundProcessTest {
    @Test
    fun aCommandStartsItAsAProcessAndTheAppTakesTheLibraryFromIt() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                val process =
                    ProcessLauncher(
                        listOf(
                            ProcessHandle
                                .current()
                                .info()
                                .command()
                                .get(),
                            "-cp",
                            System.getProperty("java.class.path"),
                            BackgroundMain::class.java.name,
                            rig.paths.dataDir.toString(),
                            rig.paths.settingsFile.toString(),
                        ),
                        rig.paths.dataDir,
                    )
                val launches = AtomicInteger()
                val launcher =
                    HeadlessLauncher {
                        launches.incrementAndGet()
                        process.launch()
                    }

                // Two commands at once start one.
                val statuses =
                    List(2) { async(Dispatchers.IO) { rig.run("status", "--json", launcher = launcher) } }.awaitAll()
                statuses.forEach { status ->
                    assertEquals(0, status.code, status.toString())
                    assertTrue("\"host\":\"HEADLESS\"" in status.out.replace(" ", ""), status.toString())
                }
                assertEquals(0, rig.run("list", "--ids", launcher = launcher).code)
                assertEquals(1, launches.get())
                // Held by that process, which this one cannot take it from.
                assertFalse(rig.libraryFree())

                // The app starts: it asks for the library, and has it once the process has quit.
                AppStart(rig.paths, log = {}).use { app ->
                    val outcome =
                        withTimeout(60.seconds) {
                            var seen = app.look()
                            while (seen == AppStart.Outcome.WAIT) {
                                delay(ProcessLock.LOOK)
                                seen = app.look()
                            }
                            seen
                        }
                    assertEquals(AppStart.Outcome.TAKEN, outcome)
                    app.lock.release()
                }
            }
        }

    @Test
    fun aSignalClosesTheLibraryWhileTheAppInTheBackgroundStillSaysItHasIt() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                val background =
                    ProcessBuilder(
                        ProcessHandle
                            .current()
                            .info()
                            .command()
                            .get(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        SignalledBackgroundMain::class.java.name,
                        rig.paths.dataDir.toString(),
                        rig.paths.settingsFile.toString(),
                        CLOSE_MILLIS.toString(),
                    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
                try {
                    val listed =
                        withTimeout(60.seconds) {
                            // Listening: it has the library.
                            while (!Files.exists(rig.paths.socket)) delay(50)
                            rig.run("list", "--ids", launcher = { error("It runs already") })
                        }
                    assertEquals(0, listed.code, listed.toString())

                    // SIGTERM, as a logout sends it: its library takes a while to close.
                    background.destroy()
                    AppStart(rig.paths, log = {}).use { app ->
                        val seen = mutableListOf<AppStart.Outcome>()
                        withTimeout(60.seconds) {
                            while (seen.lastOrNull() != AppStart.Outcome.TAKEN) {
                                seen += app.look()
                                delay(ProcessLock.LOOK)
                            }
                        }
                        // Never taken for an app that keeps the library, however long the close took.
                        assertFalse(AppStart.Outcome.APP in seen, seen.toString())
                        assertTrue(
                            seen.count { it == AppStart.Outcome.WAIT } >= AppStart.UNANSWERED_LOOKS,
                            seen.toString(),
                        )
                        app.lock.release()
                    }
                    assertTrue(background.waitFor(30, TimeUnit.SECONDS), "the app in the background did not end")
                    // Closed, not cut short: SQLite folds its write-ahead log in on a clean close.
                    val left =
                        Files.walk(rig.paths.dataDir).use { files ->
                            files.filter { it.fileName.toString().endsWith("-wal") }.toList()
                        }
                    assertEquals(emptyList(), left)
                } finally {
                    background.destroyForcibly()
                }
            }
        }

    private companion object {
        /** How long the signalled app in the background takes to close its library, on top of the close. */
        const val CLOSE_MILLIS = 3_000L
    }
}

/**
 * The app in the background as the launcher runs it, signals and all, whose close takes
 * [args]`[2]` milliseconds more: its data folder and settings file as the first arguments.
 */
object SignalledBackgroundMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val paths = CliPaths(Path.of(args[0]), Path.of(args[1]))
        val closeMillis = args[2].toLong()
        exitProcess(
            runCliBlocking(
                listOf(HEADLESS_FLAG),
                CliInstall("1.2.3", PROGRAM),
                paths,
                beforeClose = { delay(closeMillis) },
            ),
        )
    }
}

/** The app in the background of [BackgroundProcessTest]: its data folder and settings file as arguments. */
object BackgroundMain {
    @JvmStatic
    fun main(args: Array<String>) =
        runBlocking {
            val paths = CliPaths(Path.of(args[0]), Path.of(args[1]))
            val settings = SettingsRepositoryImpl(NpnLog.None, paths.settingsFile.toFile())
            // Quits soon by itself should the test fail before the app takes the library over.
            HeadlessHost(paths, settings, CliInstall("1.2.3", PROGRAM), NpnLog.None, idle = 30.seconds).run()
        }
}
