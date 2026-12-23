package dev.npn.cli

import dev.npn.core.app.desktopFileLog
import dev.npn.core.secrets.SecretKind
import dev.npn.core.secrets.desktopSecretStore
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.CliInstall
import dev.npn.core.settings.KeyringSettings
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.settings.SettingsSnapshot
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * Run one command line, as the desktop launcher does when it is started with arguments, and return
 * its exit code. A command that needs the library runs where the library is open: in the app while
 * it runs and listens, else in the app in the background ([HeadlessHost]), which it starts when none
 * runs yet. This process never opens the library: two processes on it are what the app's lock keeps
 * apart, and only the app's own work fills its index. A command that needs none (`version`,
 * `skill`, help, `status` while access is off or no library is set up) runs here.
 *
 * It reads the device settings and never writes them: only the app changes what the command line
 * may do.
 */
internal suspend fun runCli(
    argv: List<String>,
    install: CliInstall,
    paths: CliPaths,
    io: CliIo,
    log: NpnLog,
    launcher: HeadlessLauncher?,
    /** Where a command that needs the library runs; a test runs it its own way. */
    reach: suspend (List<String>, CliIo) -> Int = { args, streams -> reachHost(args, paths, launcher, streams, log) },
): Int {
    val settings = readSettings(paths, log)?.settings?.value
    val mode = settings?.cliAccess ?: CliAccess.OFF
    // Asked of no host: an install with no library set up, or a folder that is gone, says so here.
    val missing = if (settings == null) CliFailure(Exit.NO_LIBRARY, NO_LIBRARY_MESSAGE) else missingLibrary(settings)
    if (mode.enabled && missing == null && CliHost.readsLibrary(argv)) return reach(argv, io)
    // Only a command that needs the library asks for it, and none runs here while one could be opened.
    val gate = SessionGate({ mode }) { throw missing ?: CliFailure(Exit.FAILED, "This command needs the library.") }
    val code = CliHost.execute(argv, CliContext(io, mode, install, gate, log, Host.COMMAND))
    return withOutputChecked(code, io).also { io.err.flush() }
}

/** Why the library [settings] name cannot be opened by any host, or null where it can be tried. */
private fun missingLibrary(settings: SettingsSnapshot): CliFailure? {
    val location = settings.libraryLocation ?: return CliFailure(Exit.NO_LIBRARY, NO_LIBRARY_MESSAGE)
    val root = Path.of(location)
    return if (Files.isDirectory(root)) null else CliFailure(Exit.NO_LIBRARY, "The library folder $root is not there.")
}

private const val NO_LIBRARY_MESSAGE = "No library is set up yet. Start the app and choose one."

/**
 * [runCli] for a `main`, which is not a coroutine; with [HEADLESS_FLAG] alone, the app in the
 * background instead, which a command started.
 */
fun runCliBlocking(
    argv: List<String>,
    install: CliInstall,
): Int = runCliBlocking(argv, install, CliPaths.default())

@Suppress("ForbiddenMethodCall") // runBlocking: the main thread has nothing else to do while its one command runs.
internal fun runCliBlocking(
    argv: List<String>,
    install: CliInstall,
    paths: CliPaths,
    /** The app in the background's [HeadlessHost.beforeClose]: a test's slow close. */
    beforeClose: suspend () -> Unit = {},
): Int =
    runBlocking {
        if (argv == listOf(HEADLESS_FLAG)) {
            closingOnShutdown(async { runHeadless(install, paths, beforeClose) })
        } else {
            // A client: Ctrl-C ends it, and its connection with it, which stops the command in the app.
            val launcher = install.relaunch?.let { ProcessLauncher(it, paths.dataDir) }
            runCli(argv, install, paths, CliIo.system(), desktopFileLog(paths.dataDir.toString()), launcher)
        }
    }

/**
 * [work]'s result; meanwhile, a `kill` (SIGTERM, or SIGINT) stops it, and the library it has open is
 * closed before the JVM ends, as the end of its idle time would close it.
 */
private suspend fun closingOnShutdown(work: Deferred<Int>): Int {
    val signalled = AtomicBoolean(false)
    val stop =
        Thread({
            signalled.set(true)
            work.cancel()
            // The JVM is shutting down: this hook is all that waits for the library to close.
            @Suppress("ForbiddenMethodCall")
            runBlocking { withTimeoutOrNull(STOP_WAIT) { work.join() } }
        }, "npn-cli-stop")
    Runtime.getRuntime().addShutdownHook(stop)
    return try {
        work.join()
        // Stopped by the signal: the JVM ends with the signal's own status, and says nothing more.
        if (work.isCancelled && signalled.get()) Exit.FAILED.code else work.await()
    } finally {
        try {
            Runtime.getRuntime().removeShutdownHook(stop)
        } catch (_: IllegalStateException) {
            // Shutting down already: the hook runs.
        }
    }
}

/** The app in the background, until it quits. It has no window, and loads no window class. */
private suspend fun runHeadless(
    install: CliInstall,
    paths: CliPaths,
    beforeClose: suspend () -> Unit,
): Int {
    System.setProperty("java.awt.headless", "true")
    val log = desktopFileLog(paths.dataDir.toString())
    val settings = readSettings(paths, log) ?: return Exit.OK.code
    // The key is only read, and only when AI work the user asked for in the app needs it.
    val withKey = KeyringSettings(settings, desktopSecretStore(SecretKind.AI_API_KEY), log, movesStoredKey = false)
    HeadlessHost(paths, withKey, install, log, beforeClose = beforeClose).run()
    return Exit.OK.code
}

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
