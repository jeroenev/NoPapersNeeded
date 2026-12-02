package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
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
                var launches = 0
                val launcher =
                    HeadlessLauncher {
                        launches++
                        process.launch()
                    }

                val status = rig.run("status", "--json", launcher = launcher)
                assertEquals(0, status.code, status.toString())
                assertTrue("\"host\":\"HEADLESS\"" in status.out.replace(" ", ""), status.toString())
                assertEquals(0, rig.run("list", "--ids", launcher = launcher).code)
                assertEquals(1, launches)
                // Held by that process, which this one cannot take it from.
                assertFalse(rig.libraryFree())
                assertEquals(SingleInstance.Holder.HEADLESS, SingleInstance.holder(rig.paths.lockFile))

                // The app starts: it asks for the library, and has it once the process has quit.
                AppStart(rig.paths, log = {}).use { app ->
                    val outcome =
                        withTimeout(60.seconds) {
                            var seen = app.look()
                            while (seen == AppStart.Outcome.WAIT) {
                                delay(SingleInstance.LOOK_MILLIS)
                                seen = app.look()
                            }
                            seen
                        }
                    assertEquals(AppStart.Outcome.TAKEN, outcome)
                }
                SingleInstance.release()
            }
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
