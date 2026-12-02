package dev.npn.cli

import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.util.NpnLog
import dev.npn.core.util.Sensitive.Kind.PATH
import dev.npn.core.util.info
import dev.npn.core.util.runLogged
import dev.npn.core.util.sensitive
import dev.npn.core.util.warn
import jdk.net.ExtendedSocketOptions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The command line's host in the running app: it listens on the socket while the settings allow
 * command-line access, and runs each client's command on the app's own open session, so a command
 * changes the library exactly as a screen does and the window shows it at once. The app in the
 * background ([HeadlessHost]) serves its commands through one of these too.
 *
 * Every command runs under the listener: turning access off stops the commands still running, as
 * does their client going away (Ctrl-C). At most [MAX_CLIENTS] are served at once.
 */
class AppCommandLine internal constructor(
    private val settings: SettingsRepository,
    /** The library the app has open now, or null (no library yet, or one being opened or switched). */
    private val session: StateFlow<LibrarySession?>,
    private val install: CliInstall,
    private val log: NpnLog,
    private val paths: CliPaths,
    private val io: CoroutineDispatcher,
    /** How long a client that connected has to send its request. */
    private val requestWait: Duration,
    /** How long a command waits for the app to open its library, as it does just after it starts. */
    private val sessionWait: Duration,
    private val host: Host,
    /** What a handover asks of this host; null in the app, which has nothing to hand over. */
    private val onHandover: (() -> Unit)?,
) {
    /** The app's own: listening for the window's library. */
    constructor(
        settings: SettingsRepository,
        session: StateFlow<LibrarySession?>,
        install: CliInstall,
        log: NpnLog,
        paths: CliPaths = CliPaths.default(),
    ) : this(
        settings,
        session,
        install,
        log,
        paths,
        io = Dispatchers.IO,
        requestWait = 10.seconds,
        sessionWait = 30.seconds,
        host = Host.APP,
        onHandover = null,
    )

    private val served = MutableStateFlow(0)

    /** What ends [listen] early: a handover, in the app in the background. */
    @Volatile
    private var stopping: Deferred<Unit>? = null

    /** How many clients are connected now: the background host's idle clock runs while none is. */
    internal val clients: StateFlow<Int> = served.asStateFlow()

    /** Listen while access is on, and stop when it is turned off, for as long as [scope] lives. */
    fun start(scope: CoroutineScope): Job =
        scope.launch(io) {
            settings.settings
                .map { it.cliAccess.enabled }
                .distinctUntilChanged()
                .collectLatest { on -> if (on) listen() }
        }

    /**
     * Serve clients until cancelled; then the socket goes, and every command still running stops.
     * Once [stop] completes, no more clients are taken, and this returns when those being served
     * are done. False when there is no socket to listen on (logged).
     */
    internal suspend fun listen(stop: Deferred<Unit>? = null): Boolean {
        val socket = paths.socket
        val server = bind(socket) ?: return false
        stopping = stop
        log.info("Command line: listening")
        try {
            coroutineScope {
                // Closing the socket is what ends a blocked accept(): an interrupt does not, for a
                // Unix domain socket. So cancelling the listener closes it, as does [stop].
                val closer =
                    launch {
                        try {
                            stop?.await() ?: awaitCancellation()
                        } finally {
                            closeQuietly(server)
                        }
                    }
                // Launched, never run in place: this is called from the settings' collector, which
                // must stay free to see access turned off.
                launch(io) {
                    accept(server)
                    closer.cancel()
                }
            }
        } finally {
            withContext(NonCancellable) {
                closeQuietly(server)
                try {
                    Files.deleteIfExists(socket)
                } catch (e: IOException) {
                    log.warn("Command line: removing the socket failed", e)
                }
            }
        }
        return true
    }

    private fun closeQuietly(channel: Channel) {
        try {
            channel.close()
        } catch (e: IOException) {
            log.warn("Command line: closing the socket failed", e)
        }
    }

    /** Take clients until the socket closes, each served in a coroutine of its own under this one. */
    private suspend fun accept(server: ServerSocketChannel) =
        coroutineScope {
            val clients = Semaphore(MAX_CLIENTS)
            while (isActive) {
                clients.acquire()
                val channel =
                    try {
                        server.accept()
                    } catch (e: IOException) {
                        clients.release()
                        if (server.isOpen) log.warn("Command line: the socket stopped taking clients", e)
                        break
                    }
                served.update { count -> count + 1 }
                // Done however it ends, one cancelled before it ever ran included.
                launch(io) { log.runLogged("Command line: a client's command") { serve(channel) } }
                    .invokeOnCompletion {
                        closeQuietly(channel)
                        clients.release()
                        served.update { count -> count - 1 }
                    }
            }
        }

    /** The socket at [socket] in a folder only this user opens, or null (logged) where it cannot be. */
    private fun bind(socket: Path): ServerSocketChannel? =
        try {
            ownerOnlyFolder(socket.parent)
            // Only this app's process can hold the instance lock, so a socket here is one an app that
            // ended left behind.
            Files.deleteIfExists(socket)
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply { bind(UnixDomainSocketAddress.of(socket)) }
        } catch (e: IOException) {
            log.warn(
                "Command line: cannot listen at ${sensitive(socket, PATH)}; commands run only while the app is closed",
                e,
            )
            null
        } catch (e: UnsupportedOperationException) {
            log.warn("Command line: this system has no Unix domain sockets or POSIX permissions", e)
            null
        }

    /**
     * Make [folder] one only this user can open: created so, or, where it is there already, owned by
     * this user and set so. A folder someone else owns is refused.
     */
    private fun ownerOnlyFolder(folder: Path) {
        val ownerOnly = PosixFilePermissions.fromString(OWNER_ONLY)
        if (!Files.isDirectory(folder)) {
            Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(ownerOnly))
        }
        val owner = Files.getOwner(folder).name
        if (owner != currentUser()) throw IOException("The socket's folder belongs to $owner")
        if (Files.getPosixFilePermissions(folder) != ownerOnly) Files.setPosixFilePermissions(folder, ownerOnly)
    }

    private suspend fun serve(channel: SocketChannel) =
        channel.use {
            if (!fromThisUser(channel)) return@use
            val connection = Connection(channel)
            // A client that connects and says nothing is dropped, not waited for.
            val opening = withTimeoutOrNull(requestWait) { runInterruptible(io) { connection.opening() } }
            val request =
                when (opening) {
                    null -> {
                        log.info("Command line: a client sent no request in time")
                        return@use
                    }

                    Opening.Handover -> {
                        onHandover?.invoke() ?: log.info("Command line: the open app was asked for a handover")
                        return@use
                    }

                    is Opening.Run -> {
                        opening.request
                    }
                }
            if (request.protocol != PROTOCOL) {
                connection.io(Path.of("")).err.println(
                    "This command line and the running app are different versions. " +
                        "Restart the app, then run the command again.",
                )
                connection.exit(Exit.FAILED.code)
                return@use
            }
            // Handed over meanwhile: nothing ran, and the client asks again, of the app.
            if (!awaitLibrary(connection, request)) return@use
            connection.accept()
            run(connection, request)
        }

    /**
     * Wait for the library a command needs, as one waits just after the app or the app in the
     * background starts, saying so on the client's stderr when it takes a while. False when a
     * handover came first: the command must not start then.
     */
    private suspend fun awaitLibrary(
        connection: Connection,
        request: Request,
    ): Boolean {
        val stop = stopping
        val waits =
            session.value == null &&
                settings.settings.value.cliAccess.enabled &&
                settings.settings.value.libraryLocation != null &&
                CliHost.readsLibrary(request.argv)
        if (waits) {
            coroutineScope {
                val notice =
                    launch {
                        delay(NOTICE_AFTER)
                        if (!CliHost.wantsJson(request.argv)) connection.io(Path.of("")).err.println(waitingText())
                    }
                val opened = async { session.filterNotNull().first() }
                val stopped = async { stop?.await() ?: awaitCancellation() }
                withTimeoutOrNull(sessionWait) {
                    select {
                        opened.onAwait {}
                        stopped.onAwait {}
                    }
                }
                notice.cancel()
                opened.cancel()
                stopped.cancel()
            }
        }
        return stop?.isCompleted != true
    }

    private fun waitingText() =
        if (host == Host.HEADLESS) "Opening the library in the background..." else "The app is opening the library..."

    /** [request]'s command, stopped when its client goes away; its exit code goes back to a client still there. */
    private suspend fun run(
        connection: Connection,
        request: Request,
    ) = coroutineScope {
        val streams = connection.io(Path.of(request.cwd))
        val gate = SessionGate({ settings.settings.value.cliAccess }) { openLibrary() }
        val context = CliContext(streams, settings.settings.value.cliAccess, install, gate, log, host)
        val command = async { CliHost.execute(request.argv, context) }
        val client =
            launch(io) {
                runInterruptible { connection.listen() }
                if (command.isActive) {
                    log.info("Command line: the client went away; its command stops")
                    command.cancel()
                }
            }
        command.join()
        if (!command.isCancelled) {
            val code = command.await()
            streams.out.flush()
            connection.exit(code)
        }
        client.cancel()
    }

    /** Whether the client runs as this user. The folder's permissions keep others out already; this checks it. */
    private fun fromThisUser(channel: SocketChannel): Boolean {
        val peer =
            try {
                channel.getOption(ExtendedSocketOptions.SO_PEERCRED).user().name
            } catch (_: UnsupportedOperationException) {
                return true
            } catch (_: IOException) {
                return false
            }
        return (peer == currentUser()).also { same ->
            if (!same) log.warn("Command line: refused a client of another user")
        }
    }

    private fun currentUser(): String = System.getProperty("user.name")

    /**
     * The library open now, with the folder it is: the app saves a library's location before it
     * publishes the library's session, and takes the session away before it switches to another.
     * So a location read while the session is still the one published is that session's own, and
     * one read across a switch is read again.
     */
    private suspend fun openLibrary(): OpenLibrary {
        while (true) {
            settings.settings.value.libraryLocation ?: throw CliFailure(Exit.NO_LIBRARY, NO_LIBRARY_OPEN)
            // Waited for before the command started (awaitLibrary); gone again only in a switch.
            val open =
                session.value
                    ?: withTimeoutOrNull(minOf(sessionWait, SWITCH_WAIT)) { session.filterNotNull().first() }
                    ?: throw CliFailure(Exit.NO_LIBRARY, NO_LIBRARY_OPEN)
            val location = settings.settings.value.libraryLocation ?: continue
            if (session.value === open) return OpenLibrary(open, Path.of(location))
        }
    }

    private companion object {
        const val OWNER_ONLY = "rwx------"

        const val NO_LIBRARY_OPEN = "The app has no library open."

        /** How long a running command waits for the library the app switches to. */
        val SWITCH_WAIT = 30.seconds

        /** When a command that waits for the library says so. */
        val NOTICE_AFTER = 1.5.seconds

        /** Clients served at once; another waits until one is done. */
        const val MAX_CLIENTS = 8
    }
}
