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
import java.security.MessageDigest
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Where the app keeps what the command line shares with it; a test points them at a temp directory. */
class CliPaths(
    /** The app's data directory: every library's databases, the log and the lock. */
    val dataDir: Path,
    /** The device settings file, which names the library and holds the access mode. */
    val settingsFile: Path,
    /** The user's runtime directory (`$XDG_RUNTIME_DIR`), for a socket the data directory has no room for. */
    private val runtimeDir: String? = System.getenv("XDG_RUNTIME_DIR"),
) {
    val lockFile: Path get() = dataDir.resolve("instance.lock")

    /**
     * Where the running app listens for commands, in a folder only the user can open: in the data
     * directory, or where that path is longer than a socket's may be, in the runtime directory
     * under a name derived from the data directory.
     */
    val socket: Path
        get() {
            val inData = dataDir.resolve("cli").resolve(SOCKET)
            val runtime = runtimeDir?.ifBlank { null }
            if (fits(inData) || runtime == null) return inData
            val digest = MessageDigest.getInstance("SHA-256").digest(dataDir.toString().encodeToByteArray())
            val hex = digest.take(DIGEST_BYTES).joinToString("") { "%02x".format(Locale.ROOT, it) }
            val name = "no-papers-needed-$hex"
            return Path.of(runtime, name, SOCKET)
        }

    private fun fits(socket: Path) = socket.toString().encodeToByteArray().size <= MAX_SOCKET_PATH

    companion object {
        /** The app's own: what the app and a command line run by the user share. */
        fun default(): CliPaths =
            CliPaths(Path.of(PlatformDirs.appDataDir()), SettingsRepositoryImpl.defaultFile().toPath())

        private const val SOCKET = "cli.sock"

        /** A Unix domain socket's path, in bytes, without the terminating zero Linux keeps room for. */
        private const val MAX_SOCKET_PATH = 107
        private const val DIGEST_BYTES = 8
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
    private var open: OwnSession? = null

    val gate: LibraryGate = SessionGate({ settings?.settings?.value?.cliAccess ?: CliAccess.OFF }) { library() }

    private suspend fun library(): OpenLibrary {
        open?.let { return it.library }
        val (settings, location) = configured()
        val root = Path.of(location)
        if (!Files.isDirectory(root)) throw CliFailure(Exit.NO_LIBRARY, "The library folder $root is not there.")
        claimLock()
        val opened =
            try {
                OwnSession.open(paths, settings, location, log, dispatcher)
            } catch (e: CliFailure) {
                SingleInstance.release()
                throw e
            }
        open = opened
        return opened.library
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
        var unnamed = 0
        while (!SingleInstance.claim(paths.lockFile, SingleInstance.Holder.COMMAND) { log.warn(it) }) {
            val app =
                when (SingleInstance.holder(paths.lockFile)) {
                    SingleInstance.Holder.APP -> true

                    // Starting or quitting in the background, or a command of its own: done soon.
                    SingleInstance.Holder.HEADLESS, SingleInstance.Holder.COMMAND -> false.also { unnamed = 0 }

                    // Just taken, or an older app's: look again before deciding it is the app.
                    null -> ++unnamed >= SingleInstance.UNNAMED_LOOKS
                }
            if (app) throw CliFailure(Exit.APP_RUNNING, APP_RUNNING_MESSAGE)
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
            opened.close(log)
            SingleInstance.release()
        }
    }

    private companion object {
        val LOCK_POLL = 200.milliseconds
        const val APP_RUNNING_MESSAGE =
            "No Papers Needed is open, and has the library. Close the app, then run the command again."
    }
}

/**
 * A library this process opened, with the same data directories, installation id and settings as
 * the app, so to the library it is the app: by the command's own host, or by the app in the
 * background. Without cloud sync either way: neither runs a pass, nor starts an rclone process.
 */
internal class OwnSession private constructor(
    val library: OpenLibrary,
    private val deps: SessionDeps,
    private val scope: CoroutineScope,
) {
    /** Close the library and its databases. */
    suspend fun close(log: NpnLog) =
        withContext(NonCancellable) {
            runCatchingCancellable { library.session.close() }
                .onFailure { log.warn("Command line: closing the library failed", it) }
            deps.closeDb()
            scope.cancel()
        }

    companion object {
        /**
         * Open the library at [location], as the settings spell it: the app keys the library's data
         * directories by that text. A failure says why, with what it opened closed again.
         */
        suspend fun open(
            paths: CliPaths,
            settings: SettingsRepository,
            location: String,
            log: NpnLog,
            dispatcher: CoroutineDispatcher,
        ): OwnSession {
            val root = Path.of(location)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val deps =
                jvmSessionDeps(
                    libraryRoot = root,
                    dirs = AppDirs.forLibrary(location, paths.dataDir.toString()),
                    scope = scope,
                    settings = SessionSettings.from(settings),
                    installationId = settings.settings.value.installationId,
                    log = log,
                    syncTransport = null,
                )
            val session =
                runCatchingCancellable { openSession(deps) }.getOrElse { failure ->
                    deps.closeDb()
                    scope.cancel()
                    log.warn("Command line: the library did not open", failure)
                    throw CliFailure(Exit.NO_LIBRARY, "The library does not open: ${failure.reason()}")
                }
            return OwnSession(OpenLibrary(session, root), deps, scope)
        }
    }
}
