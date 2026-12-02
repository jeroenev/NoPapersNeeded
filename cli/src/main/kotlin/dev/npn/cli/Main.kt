package dev.npn.cli

import dev.npn.core.app.desktopFileLog
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds

/**
 * Run one command line, as the desktop launcher does when it is started with arguments, and return
 * its exit code. While the app runs and listens, the app runs the command on its open library.
 * Otherwise a command that needs the library runs on the app in the background ([HeadlessHost]),
 * which it starts when none runs yet; where this install cannot start one ([launcher] null), this
 * process opens the library itself, under the app's lock, and closes it again.
 *
 * It reads the device settings and never writes them: only the app changes what the command line
 * may do.
 */
suspend fun runCli(
    argv: List<String>,
    install: CliInstall,
    paths: CliPaths = CliPaths.default(),
    io: CliIo = CliIo.system(),
    log: NpnLog = desktopFileLog(paths.dataDir.toString()),
): Int = runCli(argv, install, paths, io, log, install.relaunch?.let { ProcessLauncher(it, paths.dataDir) })

internal suspend fun runCli(
    argv: List<String>,
    install: CliInstall,
    paths: CliPaths,
    io: CliIo,
    log: NpnLog,
    launcher: HeadlessLauncher?,
): Int {
    val settings = readSettings(paths, log)
    val mode = settings?.settings?.value?.cliAccess ?: CliAccess.OFF
    if (mode.enabled) {
        val answered =
            if (launcher != null && CliHost.readsLibrary(argv)) {
                runInBackground(argv, paths, launcher, io, log)
            } else {
                CliClient.run(paths.socket, argv, io, log)
            }
        answered?.let { return it }
    }
    val host = OwnHost(paths, settings, log)
    val code =
        try {
            CliHost.execute(argv, CliContext(io, mode, install, host.gate, log, Host.COMMAND))
        } finally {
            @Suppress("SuspendFunInFinallySection") // OwnHost.close does its work in NonCancellable itself.
            host.close()
        }
    return withOutputChecked(code, io).also { io.err.flush() }
}

/**
 * [runCli] for a `main`, which is not a coroutine; with [HEADLESS_FLAG] alone, the app in the
 * background instead, which a command started.
 */
@Suppress("ForbiddenMethodCall") // runBlocking: the main thread has nothing else to do while its one command runs.
fun runCliBlocking(
    argv: List<String>,
    install: CliInstall,
): Int =
    runBlocking {
        val work = async { if (argv == listOf(HEADLESS_FLAG)) runHeadless(install) else runCli(argv, install) }
        closingOnShutdown(work)
    }

/**
 * [work]'s result; meanwhile, a Ctrl-C or a `kill` (SIGINT, SIGTERM) stops it and closes the
 * library this process has open before the JVM ends, as the end of the command would. A process
 * with none open (a client the app answers) just ends.
 */
private suspend fun closingOnShutdown(work: Deferred<Int>): Int {
    val stop =
        Thread({
            if (SingleInstance.holding()) {
                work.cancel()
                // The JVM is shutting down: this hook is all that waits for the library to close.
                @Suppress("ForbiddenMethodCall")
                runBlocking {
                    if (withTimeoutOrNull(CANCEL_WAIT) { work.join() } == null) {
                        // A command blocked reading stdin cannot be cancelled: its library is closed
                        // under it. The app in the background is cancelled however it waits.
                        val host = OwnHost.current
                        withTimeoutOrNull(STOP_WAIT) { host?.close() ?: work.join() }
                    }
                }
            }
        }, "npn-cli-stop")
    Runtime.getRuntime().addShutdownHook(stop)
    return try {
        work.await()
    } finally {
        try {
            Runtime.getRuntime().removeShutdownHook(stop)
        } catch (_: IllegalStateException) {
            // Shutting down already: the hook runs.
        }
    }
}

/** The app in the background, until it quits. It has no window, and loads no window class. */
private suspend fun runHeadless(install: CliInstall): Int {
    System.setProperty("java.awt.headless", "true")
    val paths = CliPaths.default()
    val log = desktopFileLog(paths.dataDir.toString())
    val settings = readSettings(paths, log) ?: return Exit.OK.code
    HeadlessHost(paths, settings, install, log).run()
    return Exit.OK.code
}

/** How long the shutdown hook waits for a stopped command to close its library itself. */
private val CANCEL_WAIT = 1.seconds

/** How long the shutdown hook waits for the library to close. */
private val STOP_WAIT = 10.seconds

/**
 * The device settings, read; null when the app has never saved any (nothing set up, access off).
 * Only an existing file is read: loading a missing one would write a fresh installation id.
 */
private fun readSettings(
    paths: CliPaths,
    log: NpnLog,
): SettingsRepository? =
    if (Files.isRegularFile(paths.settingsFile)) SettingsRepositoryImpl(log, paths.settingsFile.toFile()) else null
