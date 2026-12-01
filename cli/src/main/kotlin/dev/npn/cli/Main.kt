package dev.npn.cli

import dev.npn.core.app.desktopFileLog
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.runBlocking
import java.nio.file.Files

/**
 * Run one command line, as the desktop launcher does when it is started with arguments, and return
 * its exit code. While the app runs and listens, the app runs the command on its open library;
 * otherwise this process opens the library itself, under the app's lock, and closes it again.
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
): Int {
    val settings = readSettings(paths, log)
    val mode = settings?.settings?.value?.cliAccess ?: CliAccess.OFF
    if (mode.enabled) {
        CliClient.run(paths.socket, argv, io, log)?.let { return it }
    }
    val host = OwnHost(paths, settings, log)
    return try {
        CliHost.execute(argv, CliContext(io, mode, install, host.gate, log, inApp = false))
    } finally {
        @Suppress("SuspendFunInFinallySection") // OwnHost.close does its work in NonCancellable itself.
        host.close()
        io.out.flush()
        io.err.flush()
    }
}

/** [runCli] for a `main`, which is not a coroutine. */
@Suppress("ForbiddenMethodCall") // runBlocking: the main thread has nothing else to do while its one command runs.
fun runCliBlocking(
    argv: List<String>,
    install: CliInstall,
): Int = runBlocking { runCli(argv, install) }

/**
 * The device settings, read; null when the app has never saved any (nothing set up, access off).
 * Only an existing file is read: loading a missing one would write a fresh installation id.
 */
private fun readSettings(
    paths: CliPaths,
    log: NpnLog,
): SettingsRepository? =
    if (Files.isRegularFile(paths.settingsFile)) SettingsRepositoryImpl(log, paths.settingsFile.toFile()) else null
