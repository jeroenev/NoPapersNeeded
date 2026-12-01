package dev.npn.cli

import dev.npn.core.app.SessionDeps
import dev.npn.core.app.jvmSessionDeps
import dev.npn.core.app.openSession
import dev.npn.core.settings.AppDirs
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.PlatformDirs
import dev.npn.core.settings.SessionSettings
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnLog
import dev.npn.core.util.reason
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.warn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Where the app keeps what the command line shares with it; a test points them at a temp directory. */
class CliPaths(
    /** The app's data directory: every library's databases, the log and the lock. */
    val dataDir: Path,
    /** The device settings file, which names the library and holds the access mode. */
    val settingsFile: Path,
) {
    val lockFile: Path get() = dataDir.resolve("instance.lock")

    /** Where the running app listens for commands, in a folder only the user can open. */
    val socket: Path get() = dataDir.resolve("cli").resolve("cli.sock")

    companion object {
        /** The app's own: what the app and a command line run by the user share. */
        fun default(): CliPaths =
            CliPaths(Path.of(PlatformDirs.appDataDir()), SettingsRepositoryImpl.defaultFile().toPath())
    }
}

/**
 * The library as the command line opens it, while the app is closed: under the app's own
 * single-instance lock, with the same data directories, installation id and settings as the app, so
 * to the library this is the app opening and closing it, never a second device.
 *
 * It opens the session and does not start it: no folder watch, no cloud sync pass, no OCR or AI
 * drain, no mail poll. A command reads what the journal and the last rescan left in the index, and
 * what an import queues waits for the app. Nothing is opened until a command asks the gate for the
 * library, so a command that needs none (or is refused by the mode) takes no lock.
 */
internal class OwnHost(
    private val paths: CliPaths,
    /** The device settings; null where the app has saved none, so access is off and no library is set. */
    private val settings: SettingsRepository?,
    private val log: NpnLog,
    private val lockWait: Duration = 10.seconds,
    /** Where the session's own background work runs; it never starts any here, but the deps want a scope. */
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private var open: Opened? = null

    private class Opened(
        val library: OpenLibrary,
        val deps: SessionDeps,
        val scope: CoroutineScope,
    )

    val gate: LibraryGate = SessionGate({ settings?.settings?.value?.cliAccess ?: CliAccess.OFF }) { library() }

    private suspend fun library(): OpenLibrary {
        open?.let { return it.library }
        val (settings, location) = configured()
        val root = Path.of(location)
        if (!Files.isDirectory(root)) throw CliFailure(Exit.NO_LIBRARY, "The library folder $root is not there.")
        claimLock()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val deps =
            jvmSessionDeps(
                libraryRoot = root,
                dirs = AppDirs.forLibrary(location, paths.dataDir.toString()),
                scope = scope,
                settings = SessionSettings.from(settings),
                installationId = settings.settings.value.installationId,
                log = log,
                // No cloud sync engine: this host runs no pass, and must not start an rclone process.
                syncTransport = null,
            )
        val session =
            runCatchingCancellable { openSession(deps) }.getOrElse { failure ->
                deps.closeDb()
                scope.cancel()
                SingleInstance.release()
                log.warn("Command line: the library did not open", failure)
                throw CliFailure(Exit.NO_LIBRARY, "The library does not open: ${failure.reason()}")
            }
        return OpenLibrary(session, root).also { open = Opened(it, deps, scope) }
    }

    /** The settings and the library they name, or a failure saying that none is set up. */
    private fun configured(): Pair<SettingsRepository, String> {
        val settings = settings
        val location = settings?.settings?.value?.libraryLocation
        if (settings == null || location == null) {
            throw CliFailure(Exit.NO_LIBRARY, "No library is set up yet. Start the app and choose one.")
        }
        return settings to location
    }

    /**
     * Take the app's lock, waiting while another command holds it. The app holds it for as long as it
     * runs, and has the library open: a command fails at once then, as two processes must never open
     * one library.
     */
    private suspend fun claimLock() {
        var waited = Duration.ZERO
        while (!SingleInstance.claim(paths.lockFile, SingleInstance.Holder.COMMAND) { log.warn(it) }) {
            if (SingleInstance.holder(paths.lockFile) == SingleInstance.Holder.APP) {
                throw CliFailure(Exit.APP_RUNNING, APP_RUNNING_MESSAGE)
            }
            if (waited >= lockWait) {
                throw CliFailure(
                    Exit.APP_RUNNING,
                    "Another command is still using the library; try again when it is done.",
                )
            }
            delay(LOCK_POLL)
            waited += LOCK_POLL
        }
    }

    /** Close what a command opened, and give the lock up. */
    suspend fun close() {
        val opened = open ?: return
        open = null
        withContext(NonCancellable) {
            runCatchingCancellable { opened.library.session.close() }
                .onFailure { log.warn("Command line: closing the library failed", it) }
            opened.deps.closeDb()
            opened.scope.cancel()
            SingleInstance.release()
        }
    }

    private companion object {
        val LOCK_POLL = 200.milliseconds
        const val APP_RUNNING_MESSAGE =
            "No Papers Needed is open, and has the library. Close the app, then run the command again."
    }
}
