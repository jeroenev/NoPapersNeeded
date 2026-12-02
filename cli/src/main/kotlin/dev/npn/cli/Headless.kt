package dev.npn.cli

import dev.npn.core.settings.SettingsRepository
import dev.npn.core.util.NpnLog
import dev.npn.core.util.info
import dev.npn.core.util.warn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// The app in the background: while no app runs, the first command that needs the library starts
// this install again without a window, and every command after it runs there over the socket, as
// it would in the open app. One process opens the library for a burst of commands instead of each
// opening it, and it does what the app does with it (the rescan, the folder watch, OCR), so the
// index is filled and kept as the app keeps it. It quits after [HeadlessHost.IDLE] without a
// command, or when the app starts and asks for the library.

/** The argument that starts the launcher as the app in the background rather than as a command. */
internal const val HEADLESS_FLAG = "--headless"

/**
 * The app in the background: the library opened and started as the app opens it, under the app's
 * lock, with the command line listening on the app's socket, and no window.
 *
 * It does the app's local work on the library (the initial rescan, the folder watch, OCR, the AI
 * enrichment the user turned on) and none of cloud sync, which waits for the app. It quits after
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
        if (!SingleInstance.claim(paths.lockFile, SingleInstance.Holder.HEADLESS) { log.warn(it) }) {
            log.info("Command line: another process has the library, so the app does not run in the background")
            return
        }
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
            val opened =
                try {
                    OwnSession.open(paths, settings, location, log, dispatcher)
                } catch (_: CliFailure) {
                    // Logged; the command that started this opens the library itself, and says why.
                    return
                }
            try {
                val library = opened.library
                library.session.start()
                // A command reads the library as the folder has it, not an index still filling.
                library.session.awaitInitialRescan()
                serve(library)
            } finally {
                @Suppress("SuspendFunInFinallySection") // OwnSession.close does its work in NonCancellable itself.
                opened.close(log)
            }
        } finally {
            SingleInstance.release()
            log.info("Command line: the app in the background has quit")
        }
    }

    private suspend fun serve(library: OpenLibrary) =
        coroutineScope {
            val stop = CompletableDeferred<Unit>()
            val commandLine =
                AppCommandLine(
                    settings = settings,
                    session = MutableStateFlow(library.session),
                    install = install,
                    log = log,
                    paths = paths,
                    io = io,
                    requestWait = REQUEST_WAIT,
                    sessionWait = Duration.ZERO,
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
            val idleWatch =
                launch {
                    awaitIdle(
                        commandLine.clients,
                        library.session.ocr.ocrStatus
                            .map { it.running },
                    )
                    if (stop.complete(Unit)) log.info("Command line: idle in the background; quitting")
                }
            log.info("Command line: the app runs in the background")
            commandLine.listen(stop)
            idleWatch.cancel()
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
 * where none will run it (it could not start, or ended before it answered) or another process has
 * the library (the open app, which does not answer, or a command that opened it itself): the
 * caller then runs the command itself, which waits for that process or says why it cannot.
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
    var waited = Duration.ZERO
    var told = false
    while (true) {
        CliClient.run(paths.socket, argv, io, log)?.let { return it }
        if (!start.worthWaiting()) return null
        if (waited >= startWait) {
            io.err.println("The app is still opening the library in the background. Run the command again in a moment.")
            return Exit.FAILED.code
        }
        if (!told && waited >= NOTICE_AFTER && !CliHost.wantsJson(argv)) {
            io.err.println("Opening the library in the background...")
            told = true
        }
        delay(LOOK)
        waited += LOOK
    }
}

/** What a command that waits for the app in the background makes of the lock, look by look. */
private class BackgroundStart(
    private val paths: CliPaths,
    private val launcher: HeadlessLauncher,
    private val log: NpnLog,
) {
    private var started: (() -> Boolean)? = null
    private var unnamed = 0
    private var appLooks = 0

    /**
     * Whether the app in the background will answer soon: it holds the lock, or has been started
     * and is still starting. False where the command had better be run by its own process.
     */
    fun worthWaiting(): Boolean =
        if (SingleInstance.isHeld(paths.lockFile)) {
            heldBy(SingleInstance.holder(paths.lockFile))
        } else {
            startOrStarting()
        }

    private fun heldBy(holder: SingleInstance.Holder?): Boolean =
        when (holder) {
            // An app that has just started listens in a moment; one that does not is the caller's to report.
            SingleInstance.Holder.APP -> ++appLooks < APP_LOOKS

            SingleInstance.Holder.COMMAND -> false

            SingleInstance.Holder.HEADLESS -> true.also { unnamed = 0 }

            null -> ++unnamed < SingleInstance.UNNAMED_LOOKS
        }

    private fun startOrStarting(): Boolean {
        val running = started ?: return start()
        return running().also { alive ->
            if (!alive) log.warn("Command line: the app in the background ended before it answered")
        }
    }

    private fun start(): Boolean =
        try {
            started = launcher.launch()
            true
        } catch (e: IOException) {
            log.warn("Command line: the app did not start in the background", e)
            false
        }
}

/**
 * For the app that starts while the app runs in the background: ask it to hand the library over.
 * It takes no more commands, and quits once those it runs are done, which frees the app's lock.
 * False when nothing listens (it is still opening the library, or quitting already).
 */
fun askBackgroundForLibrary(paths: CliPaths = CliPaths.default()): Boolean = CliClient.handover(paths.socket)

private val LOOK = 100.milliseconds

/** How long a command waits for the app in the background to open the library: a first open hashes every file. */
private val START_WAIT = 3.minutes

/** When a command that waits for the app in the background says so. */
private val NOTICE_AFTER = 1.5.seconds

/** Looks, [LOOK] apart, at an app that holds the lock and does not answer yet. */
private const val APP_LOOKS = 100
