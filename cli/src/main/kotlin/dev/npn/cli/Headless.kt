package dev.npn.cli

import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.util.NpnLog
import dev.npn.core.util.info
import dev.npn.core.util.warn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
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
 * It listens as soon as it holds the lock, so a command waits in it for the library to open, and
 * the app that starts meanwhile can ask for the library at once rather than after the opening. It
 * does the app's local work on the library (the initial rescan, the folder watch, OCR) and none of
 * what waits for the app ([OwnSession]: cloud sync, mail, AI nobody asked for here). It quits after
 * [idle] with no client connected and no OCR running, or after a handover, once the commands it
 * runs are done.
 */
internal class HeadlessHost(
    private val paths: CliPaths,
    private val settings: SettingsRepository,
    private val install: CliInstall,
    private val log: NpnLog,
    private val idle: Duration = IDLE,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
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
            SingleInstance.release()
            log.info("Command line: the app in the background has quit")
        }
    }

    /**
     * Take the app's lock as [SingleInstance.Holder.HEADLESS]; false where another process has it,
     * or the filesystem cannot lock, where nothing would keep this process the only one.
     */
    private suspend fun claim(): Boolean {
        val watch = LockWatch(paths.lockFile, SingleInstance.Holder.HEADLESS) { log.warn(it) }
        while (true) {
            when (watch.look()) {
                LockWatch.Seen.Claimed -> {
                    if (SingleInstance.guarded) return true
                    log.warn("Command line: this filesystem cannot lock, so the app does not run in the background")
                    return false
                }

                is LockWatch.Seen.HeldBy -> {
                    log.info("Command line: another process has the library, so the app does not run in the background")
                    return false
                }

                LockWatch.Seen.Unnamed -> {
                    delay(SingleInstance.LOOK)
                }
            }
        }
    }

    /**
     * Listen, and meanwhile live the library's life: open it, start it, read the folder, serve
     * until idle. A handover, or a listener that stopped (it could not bind, or lost its socket),
     * cuts that life short wherever it is, the opening included. Then no more clients are taken,
     * the commands still running finish, and the library is closed.
     */
    private suspend fun serve(location: String) =
        coroutineScope {
            val stop = CompletableDeferred<Unit>()
            val session = MutableStateFlow<LibrarySession?>(null)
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
                    onHandover = {
                        if (stop.complete(
                                Unit,
                            )
                        ) {
                            log.info("Command line: the app asked for the library; handing it over")
                        }
                    },
                )
            val listening = async { commandLine.listen(stop) }
            val opened = AtomicReference<OwnSession?>(null)
            try {
                val life = launch { live(location, session, commandLine, opened) }
                select {
                    life.onJoin {}
                    stop.onAwait {}
                    listening.onJoin {}
                }
                life.cancelAndJoin()
                stop.complete(Unit)
                // Once the commands it runs are done.
                listening.await()
            } finally {
                @Suppress("SuspendFunInFinallySection") // OwnSession.close does its work in NonCancellable itself.
                opened.get()?.close(log)
            }
        }

    /** The library's life in the background, until idle; what it opened is in [opened], for [serve] to close. */
    private suspend fun live(
        location: String,
        session: MutableStateFlow<LibrarySession?>,
        commandLine: AppCommandLine,
        opened: AtomicReference<OwnSession?>,
    ) {
        val own =
            try {
                // Closes what it opened itself when it fails, or is cancelled.
                OwnSession.open(paths, settings, location, log, dispatcher)
            } catch (_: CliFailure) {
                // Logged; the command that started this opens the library itself, and says why.
                return
            }
        opened.set(own)
        val library = own.library.session
        library.start()
        // A command reads the library as the folder has it, not an index still filling.
        library.awaitInitialRescan()
        session.value = library
        log.info("Command line: the app runs in the background")
        awaitIdle(commandLine.clients, library.ocr.ocrStatus.map { it.running })
        log.info("Command line: idle in the background; quitting")
    }

    /** Return once [idle] has passed with no client connected and no OCR running. */
    private suspend fun awaitIdle(
        clients: Flow<Int>,
        ocrRunning: Flow<Boolean>,
    ) {
        val busy =
            combine(
                clients,
                ocrRunning,
            ) { connected, reading -> connected > 0 || reading }.distinctUntilChanged()
        while (true) {
            busy.first { !it }
            if (withTimeoutOrNull(idle) { busy.first { it } } == null) return
        }
    }

    companion object {
        /** How long the app stays in the background with nothing to do. */
        val IDLE = 5.minutes

        private val REQUEST_WAIT = 10.seconds

        /** How long a command waits in it for the library to open: a first open hashes every file. */
        private val OPEN_WAIT = 3.minutes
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
) : HeadlessLauncher {
    override fun launch(): () -> Boolean {
        Files.createDirectories(workDir)
        val process =
            ProcessBuilder(listOfNotNull(setsid) + command + HEADLESS_FLAG)
                .directory(workDir.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(File(NULL_DEVICE)))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        return process::isAlive
    }

    private companion object {
        val SETSID = listOf("/usr/bin/setsid", "/bin/setsid")
        const val NULL_DEVICE = "/dev/null"
    }
}

/**
 * Run [argv] on the app in the background: the one there is, or one this starts and waits for. Null
 * where none will run it (it could not start, or ended before it answered; the filesystem cannot
 * lock) or another process has the library (the open app, which does not answer, or a command
 * that opened it itself): the caller then runs the command itself, which waits for that process or
 * says why it cannot.
 */
internal suspend fun runInBackground(
    argv: List<String>,
    paths: CliPaths,
    launcher: HeadlessLauncher,
    io: CliIo,
    log: NpnLog,
    startWait: Duration = START_WAIT,
): Int? {
    val start = BackgroundStart(paths, launcher, log)
    try {
        var waited = Duration.ZERO
        var told = false
        while (true) {
            CliClient.run(paths.socket, argv, io, log)?.let { return it }
            if (!start.worthWaiting()) return null
            if (waited >= startWait) {
                io.err.println("The app did not answer in time. Run the command again in a moment.")
                return Exit.FAILED.code
            }
            if (!told && waited >= NOTICE_AFTER && !CliHost.wantsJson(argv)) {
                io.err.println(
                    if (start.launched) "Starting the app in the background..." else "Waiting for the app...",
                )
                told = true
            }
            delay(SingleInstance.LOOK)
            waited += SingleInstance.LOOK
        }
    } finally {
        start.close()
    }
}

/**
 * What a command that waits for the app in the background makes of the locks, look by look. It
 * starts one only while it holds the [StartLock] and has found the library free, and holds that
 * lock until the process it started holds the library: so no two commands start one, and none
 * starts one while the app takes the library over.
 */
private class BackgroundStart(
    private val paths: CliPaths,
    private val launcher: HeadlessLauncher,
    private val log: NpnLog,
) : AutoCloseable {
    private val start = StartLock(paths.startLock)
    private val watch = LockWatch(paths.lockFile, SingleInstance.Holder.COMMAND) { log.warn(it) }
    private var running: (() -> Boolean)? = null
    private var appLooks = 0

    /** Whether this command started the app in the background. */
    var launched = false
        private set

    /**
     * Whether the app will answer soon: in the background, started or starting, or the app that
     * has just started. False where the command had better be run by its own process.
     */
    fun worthWaiting(): Boolean {
        running?.let { alive ->
            if (alive()) {
                // It holds the library: another command, or the app, may look at it now.
                if (start.held && SingleInstance.holder(paths.lockFile) == SingleInstance.Holder.HEADLESS) {
                    start.release()
                }
                return true
            }
            // Ended: it quit for the app, which then has the library, or could not start.
            running = null
            start.release()
        }
        return when (start.take()) {
            StartLock.Take.UNSUPPORTED -> false

            // Another command starts the app in the background, or the app takes the library.
            StartLock.Take.BUSY -> true

            StartLock.Take.TAKEN -> look()
        }
    }

    private fun look(): Boolean =
        when (val seen = watch.look()) {
            LockWatch.Seen.Claimed -> {
                SingleInstance.release()
                if (launched) {
                    // The one it started ended, and nothing took the library since.
                    log.warn("Command line: the app in the background ended before it answered")
                    start.release()
                    false
                } else {
                    launch()
                }
            }

            is LockWatch.Seen.HeldBy -> {
                start.release()
                heldBy(seen.holder)
            }

            LockWatch.Seen.Unnamed -> {
                start.release()
                true
            }
        }

    private fun heldBy(holder: SingleInstance.Holder): Boolean =
        when (holder) {
            // An app that has just started listens in a moment; one that does not is the caller's to report.
            SingleInstance.Holder.APP -> ++appLooks < APP_LOOKS

            SingleInstance.Holder.HEADLESS -> true

            SingleInstance.Holder.COMMAND -> false
        }

    /** Start it, holding on to the start lock until it holds the library. */
    private fun launch(): Boolean =
        try {
            running = launcher.launch()
            launched = true
            true
        } catch (e: IOException) {
            log.warn("Command line: the app did not start in the background", e)
            start.release()
            false
        }

    override fun close() = start.release()
}

/**
 * For the app that starts while the app runs in the background: ask it to hand the library over.
 * It takes no more commands, and quits once those it runs are done, which frees the app's lock.
 * False when nothing listens (it is still opening the library, or quitting already).
 */
fun askBackgroundForLibrary(paths: CliPaths = CliPaths.default()): Boolean = CliClient.handover(paths.socket)

/** How long a command waits for the app to take it: the app in the background to start, or a handover. */
private val START_WAIT = 3.minutes

/** When a command that waits for the app, or for the library in it, says so. */
internal val NOTICE_AFTER = 1.5.seconds

/** Looks, [SingleInstance.LOOK] apart, at an app that holds the lock and does not answer yet: 10 s. */
private const val APP_LOOKS = 50
