package dev.npn.cli

import dev.npn.core.app.SessionDeps
import dev.npn.core.app.jvmSessionDeps
import dev.npn.core.app.openSession
import dev.npn.core.mail.UnsupportedMailTransport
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Where the app keeps what the command line shares with it; a test points them at a temp directory. */
class CliPaths(
    /** The app's data directory: every library's databases, the log and the lock. */
    val dataDir: Path,
    /** The device settings file, which names the library and holds the access mode. */
    val settingsFile: Path,
    /** The user's runtime directory, for a socket the data directory has no room for ([runtimeDir]). */
    private val runtimeDir: String? = runtimeDir(),
) {
    val lockFile: Path get() = dataDir.resolve("instance.lock")

    /** Held by whoever is starting the app in the background, or the app while it takes the library ([StartLock]). */
    val startLock: Path get() = dataDir.resolve("start.lock")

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

        /**
         * The user's runtime directory, the same for every process of the user's: `$XDG_RUNTIME_DIR`,
         * or where that is unset (cron, `su`) the folder systemd makes for the user, `/run/user/<uid>`.
         * In a Flatpak, the app's own folder in it, which every sandbox of the app shares; its root
         * is each sandbox's own.
         */
        internal fun runtimeDir(env: (String) -> String? = System::getenv): String? {
            val base =
                env("XDG_RUNTIME_DIR")?.ifBlank { null }
                    ?: userRuntimeDir()?.takeIf { Files.isDirectory(Path.of(it)) }
                    ?: return null
            return env("FLATPAK_ID")?.ifBlank { null }?.let { Path.of(base, "app", it).toString() } ?: base
        }

        /** `/run/user/<uid>`, this process's user's, read from what `/proc/self` belongs to. */
        private fun userRuntimeDir(): String? =
            try {
                "/run/user/${Files.getAttribute(Path.of("/proc/self"), "unix:uid")}"
            } catch (_: IOException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }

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
    private val open = AtomicReference<OwnSession?>(null)
    private val closing = Mutex()

    val gate: LibraryGate = SessionGate({ settings?.settings?.value?.cliAccess ?: CliAccess.OFF }) { library() }

    private suspend fun library(): OpenLibrary {
        open.get()?.let { return it.library }
        val (settings, location) = configured()
        val root = Path.of(location)
        if (!Files.isDirectory(root)) throw CliFailure(Exit.NO_LIBRARY, "The library folder $root is not there.")
        claimLock()
        var opened: OwnSession? = null
        try {
            opened = OwnSession.open(paths, settings, location, log, dispatcher)
        } finally {
            // Not opened (it failed, or the command was stopped): the lock is nobody's again.
            if (opened == null) SingleInstance.release()
        }
        open.set(opened)
        current = this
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
     * one library. Where the filesystem cannot lock, nothing would keep two commands apart: the
     * command runs only through the open app there.
     */
    private suspend fun claimLock() {
        var waited = Duration.ZERO
        val watch = LockWatch(paths.lockFile, SingleInstance.Holder.COMMAND) { log.warn(it) }
        while (true) {
            val seen = watch.look()
            if (seen == LockWatch.Seen.Claimed && SingleInstance.guarded) return
            refusal(seen, waited)?.let { throw it }
            delay(SingleInstance.LOOK)
            waited += SingleInstance.LOOK
        }
    }

    /** Why the command cannot have the library, given what a look [seen] after [waited]; null to look again. */
    private fun refusal(
        seen: LockWatch.Seen,
        waited: Duration,
    ): CliFailure? =
        when {
            seen == LockWatch.Seen.Claimed -> {
                // Claimed without a lock: nothing keeps another command from opening it too.
                SingleInstance.release()
                CliFailure(Exit.FAILED, UNGUARDED_MESSAGE)
            }

            // The app has the library for as long as it runs; one in the background, or a command
            // of its own, is done soon.
            seen == LockWatch.Seen.HeldBy(SingleInstance.Holder.APP) -> {
                CliFailure(Exit.APP_RUNNING, APP_RUNNING_MESSAGE)
            }

            waited >= lockWait -> {
                CliFailure(Exit.BUSY, "Another command is still using the library; try again when it is done.")
            }

            else -> {
                null
            }
        }

    /**
     * Close what a command opened, and give the lock up: once, whoever calls it first. A second
     * caller (the shutdown hook, while the command closes it itself) returns once that close is done.
     */
    suspend fun close() =
        withContext(NonCancellable) {
            closing.withLock {
                val opened = open.getAndSet(null) ?: return@withLock
                opened.close(log)
                SingleInstance.release()
                if (current === this@OwnHost) current = null
            }
        }

    companion object {
        /**
         * The host with a library open in this process, for the shutdown hook: a command stopped by
         * Ctrl-C while it waits on stdin cannot be cancelled, so the hook closes its library under it.
         */
        @Volatile
        internal var current: OwnHost? = null
            private set

        private const val UNGUARDED_MESSAGE =
            "The app's data folder is on a filesystem that cannot lock files, where two commands could open " +
                "the library at once. Open the app: commands then run through it."
        private const val APP_RUNNING_MESSAGE =
            "No Papers Needed is open, and has the library. Close the app, then run the command again."
    }
}

/**
 * A library this process opened, with the same data directories, installation id and settings as
 * the app, so to the library it is the app: by the command's own host, or by the app in the
 * background. Neither has anybody at it, so neither does what only the app the user opened does:
 * no cloud sync pass or rclone process, no mail check, and no AI nobody asked for here (automatic
 * vision OCR, enrichment, queued edit runs), which all wait for the app.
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
                    settings = unattended(SessionSettings.from(settings)),
                    installationId = settings.settings.value.installationId,
                    log = log,
                    syncTransport = null,
                    mailTransport = UnsupportedMailTransport,
                )
            var opened = false
            try {
                val session =
                    runCatchingCancellable { openSession(deps) }.getOrElse { failure ->
                        log.warn("Command line: the library did not open", failure)
                        throw CliFailure(Exit.NO_LIBRARY, "The library does not open: ${failure.reason()}")
                    }
                opened = true
                return OwnSession(OpenLibrary(session, root), deps, scope)
            } finally {
                // Failed, or stopped while opening (a handover, a kill): closed all the same.
                @Suppress("SuspendFunInFinallySection") // closeUnopened does its work in NonCancellable itself.
                if (!opened) closeUnopened(deps, scope)
            }
        }

        /**
         * [settings] for a library nobody is at: no AI that nobody asked for here, which waits for
         * the app as for a reached spending limit (the documents OCR reads are still queued for
         * enrichment).
         */
        private fun unattended(settings: SessionSettings) =
            SessionSettings(
                ocrLanguage = settings.ocrLanguage,
                legacyLibrarySettings = settings.legacyLibrarySettings,
                aiConfig = settings.aiConfig,
                holdUnattendedAi = true,
            )

        private suspend fun closeUnopened(
            deps: SessionDeps,
            scope: CoroutineScope,
        ) = withContext(NonCancellable) {
            deps.closeDb()
            scope.cancel()
        }
    }
}
