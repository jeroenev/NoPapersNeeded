package dev.npn.cli

import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.CliInstall
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.util.NpnLog
import dev.npn.core.util.info
import dev.npn.core.util.warn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// The app in the background: while no app runs, the first command that needs the library starts
// this install again without a window, and every command after it runs there over the socket, as
// it would in the open app. One process opens the library for a burst of commands instead of each
// opening it, and it does the app's local work on it (the rescan, the folder watch, OCR), so the
// index is filled and kept as the app keeps it. It quits after [HeadlessHost.IDLE] without a
// command, or when the app starts and asks for the library.

/** The argument that starts the launcher as the app in the background rather than as a command. */
internal const val HEADLESS_FLAG = "--headless"

/**
 * The app in the background: the library opened and started as the app opens it, under the app's
 * lock, with the command line listening on the app's socket, and no window.
 *
 * It listens as soon as it holds the lock, and until it lets go of it: a command waits in it for the
 * library to open, the app that starts meanwhile is told at once that this has the library and asks
 * for it, and nobody finds the library held with nobody answering. It does the app's local work on
 * the library (the initial rescan, the folder watch, OCR) and none of what waits for the app
 * ([OwnSession]: cloud sync, mail, AI nobody asked for here). It quits after [idle] with no client
 * connected and no OCR running, or after a handover, once the commands it runs are done.
 */
internal class HeadlessHost(
    private val paths: CliPaths,
    private val settings: SettingsRepository,
    private val install: CliInstall,
    private val log: NpnLog,
    private val idle: Duration = IDLE,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Runs before the library closes; a test's stand-in for a close that takes a while. */
    private val beforeClose: suspend () -> Unit = {},
) {
    private val lock = ProcessLock(paths.lockFile)

    /** Run until idle or handed over; returns at once when another process has the library. */
    suspend fun run() {
        if (!claim()) return
        try {
            val location = settings.settings.value.libraryLocation
            if (location == null || !settings.settings.value.cliAccess.enabled) {
                log.info("Command line: no library or no access, so the app does not run in the background")
                return
            }
            if (!Files.isDirectory(Path.of(location))) {
                log.warn("Command line: the library folder is not there, so the app does not run in the background")
                return
            }
            serve(location)
        } finally {
            lock.release()
            log.info("Command line: the app in the background has quit")
        }
    }

    /**
     * Take the app's lock; false where another process has it, or the filesystem cannot lock, where
     * nothing would keep this process the only one. The command that started this holds the start
     * lock, so nothing else takes it meanwhile.
     */
    private fun claim(): Boolean =
        when (lock.claim()) {
            ProcessLock.Claim.TAKEN -> {
                true
            }

            ProcessLock.Claim.HELD -> {
                log.info("Command line: another process has the library, so the app does not run in the background")
                false
            }

            ProcessLock.Claim.UNSUPPORTED -> {
                log.warn("Command line: this filesystem cannot lock, so the app does not run in the background")
                false
            }
        }

    /**
     * Listen, and meanwhile live the library's life: open it, start it, read the folder, serve
     * until idle. A handover, or a listener that stopped (it could not bind, or lost its socket),
     * cuts that life short wherever it is, the opening included. Then no more commands are taken,
     * the commands still running finish, and the library is closed; only then does the socket go.
     * Cancelled (a signal), it stops the commands still running instead of waiting for them.
     */
    private suspend fun serve(location: String) =
        coroutineScope {
            val session = MutableStateFlow<LibrarySession?>(null)
            val failure = MutableStateFlow<CliFailure?>(null)
            val commandLine =
                AppCommandLine(
                    settings = settings,
                    session = session,
                    install = install,
                    log = log,
                    paths = paths,
                    io = io,
                    requestWait = REQUEST_WAIT,
                    sessionWait = OPEN_WAIT,
                    host = Host.HEADLESS,
                    failure = failure,
                )
            // Not this coroutine's child: it goes on answering while the library closes, cancelled or not.
            val listener = CoroutineScope(SupervisorJob() + io)
            val listening = listener.async { commandLine.listen() }
            val opened = AtomicReference<OwnSession?>(null)
            try {
                val life = launch { live(location, session, failure, commandLine, opened) }
                select {
                    life.onJoin {}
                    commandLine.stopping.onAwait {}
                    listening.onJoin {}
                }
                life.cancelAndJoin()
                commandLine.stopTaking()
                commandLine.awaitCommandsDone()
            } finally {
                withContext(NonCancellable) {
                    commandLine.stopTaking()
                    // Done already, unless this was cancelled: then they stop, as for a client gone.
                    commandLine.abortCommands()
                    commandLine.awaitCommandsDone()
                    opened.get()?.let { own ->
                        beforeClose()
                        own.close(log)
                    }
                    listening.cancelAndJoin()
                    listener.cancel()
                }
            }
        }

    /**
     * The library's life in the background, until idle; what it opened is in [opened], for [serve] to
     * close. A library that does not open says why to the commands that wait, and to those that come
     * in a moment (the command that started this among them), then quits.
     */
    private suspend fun live(
        location: String,
        session: MutableStateFlow<LibrarySession?>,
        failure: MutableStateFlow<CliFailure?>,
        commandLine: AppCommandLine,
        opened: AtomicReference<OwnSession?>,
    ) {
        val own =
            try {
                // Closes what it opened itself when it fails, or is cancelled.
                OwnSession.open(paths, settings, location, log, dispatcher)
            } catch (e: CliFailure) {
                failure.value = e
                awaitIdle(commandLine.clients, flowOf(false), FAILED_LINGER)
                return
            }
        opened.set(own)
        val library = own.library.session
        library.start()
        // A command reads the library as the folder has it, not an index still filling.
        library.awaitInitialRescan()
        session.value = library
        log.info("Command line: the app runs in the background")
        awaitIdle(commandLine.clients, library.ocr.ocrStatus.map { it.running }, idle)
        log.info("Command line: idle in the background; quitting")
    }

    /** Return once [quiet] has passed with no client connected and no OCR running. */
    private suspend fun awaitIdle(
        clients: Flow<Int>,
        ocrRunning: Flow<Boolean>,
        quiet: Duration,
    ) {
        val busy =
            combine(
                clients,
                ocrRunning,
            ) { connected, reading -> connected > 0 || reading }.distinctUntilChanged()
        while (true) {
            busy.first { !it }
            if (withTimeoutOrNull(quiet) { busy.first { it } } == null) return
        }
    }

    companion object {
        /** How long the app stays in the background with nothing to do. */
        val IDLE = 5.minutes

        private val REQUEST_WAIT = 10.seconds

        /** How long a command waits in it for the library to open: a first open hashes every file. */
        private val OPEN_WAIT = 3.minutes

        /** How long it stays, quiet, after the library did not open: the command that started it asks in a moment. */
        private val FAILED_LINGER = 5.seconds
    }
}

/** Starts this install as the app in the background. */
internal fun interface HeadlessLauncher {
    /** Start it, and return whether it still runs, to ask later. Throws [IOException] where it cannot start. */
    fun launch(): () -> Boolean
}

/**
 * Starts [command] with [HEADLESS_FLAG] as a process of its own: in a session of its own where
 * `setsid` is there, so the terminal's Ctrl-C and hangup, which go to the command that started it,
 * never reach it; with no stdin, stdout or stderr, so a pipe the command writes to ends when the
 * command does; and in [workDir], never the folder the command ran in.
 */
internal class ProcessLauncher(
    private val command: List<String>,
    private val workDir: Path,
    private val setsid: String? = SETSID.firstOrNull { File(it).canExecute() },
    /** The environment this process has, which the one it starts gets, less [OWN_ONLY]. */
    private val inherited: Map<String, String> = System.getenv(),
) : HeadlessLauncher {
    override fun launch(): () -> Boolean {
        Files.createDirectories(workDir)
        val builder = ProcessBuilder(listOfNotNull(setsid) + command + HEADLESS_FLAG)
        builder.environment().apply {
            clear()
            putAll(inherited - OWN_ONLY)
        }
        val process =
            builder
                .directory(workDir.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(File(NULL_DEVICE)))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        return process::isAlive
    }

    internal companion object {
        private val SETSID = listOf("/usr/bin/setsid", "/bin/setsid")
        private const val NULL_DEVICE = "/dev/null"

        /**
         * What this process's own launcher set for itself alone. jpackage's launcher marks the JVM it
         * starts with `_JPACKAGE_LAUNCHER`; a launcher that finds it set takes itself for that JVM's
         * start and hands its arguments to the JVM, which refuses `--headless` as an option of its own.
         */
        val OWN_ONLY = setOf("_JPACKAGE_LAUNCHER")
    }
}

/**
 * For the app that starts while another process has the library: ask which it is. The app in the
 * background hands the library over: it takes no more commands, and quits once those it runs are
 * done, which frees the app's lock.
 */
fun askForLibrary(paths: CliPaths = CliPaths.default()): Holder = CliClient.handover(paths.socket)
