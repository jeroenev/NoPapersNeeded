package dev.npn.cli

import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.CliAccess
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
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The command line's host in the running app: it listens on the socket while the settings allow
 * command-line access, and runs each client's command on the app's own open session, so a command
 * changes the library exactly as a screen does and the window shows it at once. The app in the
 * background ([HeadlessHost]) serves its commands through one of these too.
 *
 * Every command runs under the listener: turning access off, or down to reading only, stops the
 * commands still running, as does their client going away (Ctrl-C). At most [MAX_CLIENTS] commands
 * run at once; a client beyond them is closed before its command starts, and asks again.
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
    /** Runs one command; a test runs its own. */
    private val execute: suspend (List<String>, CliContext) -> Int = CliHost::execute,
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

    /** How many clients are connected now: the background host's idle clock runs while none is. */
    internal val clients: StateFlow<Int> = served.asStateFlow()

    /** This process's user, whom the socket's folder and every client must be. */
    private val thisUser: UserPrincipal? by lazy(::ownUser)

    /**
     * Listen while access is on, for as long as [scope] lives. Turning it off stops listening; less
     * access than before (changes no longer allowed) listens anew, so no command started under the
     * old mode goes on.
     */
    fun start(scope: CoroutineScope): Job =
        scope.launch(io) {
            var last: CliAccess? = null
            var lowered = 0
            settings.settings
                .map { it.cliAccess }
                .distinctUntilChanged()
                .map { access ->
                    val before = last
                    if (before != null && before.exceeds(access)) lowered++
                    last = access
                    access.enabled to lowered
                }.distinctUntilChanged()
                .collectLatest { (on, _) -> if (on) listen() }
        }

    /**
     * Serve clients until cancelled; then the socket goes, and every command still running stops.
     * Once [stop] completes, no more clients are taken, and this returns when those being served
     * are done. False when there is no socket to listen on (logged).
     */
    internal suspend fun listen(stop: Deferred<Unit>? = null): Boolean {
        val socket = paths.socket
        val server = bind(socket) ?: return false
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
                    accept(server, stop)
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

    /**
     * Take clients until the socket closes, each served in a coroutine of its own under this one. A
     * client is taken at once, so a handover is read while every command slot is busy; at most
     * [MAX_CONNECTIONS] wait to say what they want.
     */
    private suspend fun accept(
        server: ServerSocketChannel,
        stop: Deferred<Unit>?,
    ) = coroutineScope {
        val connections = Semaphore(MAX_CONNECTIONS)
        val runs = Semaphore(MAX_CLIENTS)
        while (isActive) {
            connections.acquire()
            val channel =
                try {
                    server.accept()
                } catch (e: IOException) {
                    connections.release()
                    if (server.isOpen) log.warn("Command line: the socket stopped taking clients", e)
                    break
                }
            served.update { count -> count + 1 }
            // Done however it ends, one cancelled before it ever ran included.
            launch(io) { log.runLogged("Command line: a client's command") { serve(channel, runs, stop) } }
                .invokeOnCompletion {
                    closeQuietly(channel)
                    connections.release()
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
     * Make [folder] one only this user can open: created so, or, where it is there already, a folder
     * (not a link to one) owned by this user and set so. Anything else is refused.
     */
    private fun ownerOnlyFolder(folder: Path) {
        val ownerOnly = PosixFilePermissions.fromString(OWNER_ONLY)
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(folder)) {
            Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(ownerOnly))
        }
        val owner = Files.getOwner(folder, LinkOption.NOFOLLOW_LINKS)
        val refused =
            when {
                Files.isSymbolicLink(folder) -> "The socket's folder is a symbolic link"
                thisUser == null -> "Cannot tell which user this process runs as"
                owner != thisUser -> "The socket's folder belongs to ${owner.name}"
                else -> null
            }
        refused?.let { throw IOException(it) }
        if (Files.getPosixFilePermissions(folder, LinkOption.NOFOLLOW_LINKS) != ownerOnly) {
            Files.setPosixFilePermissions(folder, ownerOnly)
        }
    }

    private suspend fun serve(
        channel: SocketChannel,
        runs: Semaphore,
        stop: Deferred<Unit>?,
    ) = channel.use {
        if (!fromThisUser(channel)) return@use
        val connection = Connection(channel) { stop?.isCompleted == true }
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
        // As many commands run as there are slots: this client asks again in a moment, as nothing ran.
        if (!runs.tryAcquire()) {
            log.info("Command line: every command slot is busy; a client asks again")
            return@use
        }
        try {
            when (awaitLibrary(connection, request, stop)) {
                // Handed over meanwhile: nothing ran, and the client asks again, of the app.
                Wait.STOPPED -> {
                    return@use
                }

                Wait.TIMED_OUT -> {
                    val streams = connection.io(Path.of(request.cwd))
                    connection.exit(CliHost.fail(streams, CliHost.wantsJson(request.argv), Exit.BUSY, notOpenYet()))
                    return@use
                }

                Wait.READY -> {}
            }
            connection.accept()
            run(connection, request)
        } finally {
            runs.release()
        }
    }

    /** What [awaitLibrary] came to. */
    private enum class Wait { READY, STOPPED, TIMED_OUT }

    /**
     * Wait for the library a command needs, as one waits just after the app or the app in the
     * background starts, saying so on the client's stderr when it takes a while.
     */
    private suspend fun awaitLibrary(
        connection: Connection,
        request: Request,
        stop: Deferred<Unit>?,
    ): Wait {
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
        return when {
            stop?.isCompleted == true -> Wait.STOPPED
            waits && session.value == null -> Wait.TIMED_OUT
            else -> Wait.READY
        }
    }

    private fun waitingText() =
        if (host == Host.HEADLESS) "Opening the library in the background..." else "The app is opening the library..."

    private fun notOpenYet() =
        if (host == Host.HEADLESS) {
            "The app in the background is still reading the library (a first open reads every file). " +
                "Run the command again in a while."
        } else {
            "The app has not opened the library yet. Run the command again once its window shows the library."
        }

    /** [request]'s command, stopped when its client goes away; its exit code goes back to a client still there. */
    private suspend fun run(
        connection: Connection,
        request: Request,
    ) = coroutineScope {
        val streams = connection.io(Path.of(request.cwd))
        val gate = SessionGate({ settings.settings.value.cliAccess }) { openLibrary() }
        val context = CliContext(streams, settings.settings.value.cliAccess, install, gate, log, host)
        val command = async { execute(request.argv, context) }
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
            try {
                streams.out.flush()
                connection.exit(code)
            } catch (_: IOException) {
                log.info("Command line: the client left before its command ended")
            }
        }
        client.cancel()
    }

    /** Whether the client runs as this user. The folder's permissions keep others out already; this checks it. */
    private fun fromThisUser(channel: SocketChannel): Boolean {
        val peer =
            try {
                channel.getOption(ExtendedSocketOptions.SO_PEERCRED).user()
            } catch (_: UnsupportedOperationException) {
                return true
            } catch (_: IOException) {
                return false
            }
        return (peer == thisUser).also { same ->
            if (!same) log.warn("Command line: refused a client of another user")
        }
    }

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
                    ?: throw CliFailure(Exit.BUSY, notOpenYet())
            val location = settings.settings.value.libraryLocation ?: continue
            if (session.value === open) return OpenLibrary(open, Path.of(location))
        }
    }

    private companion object {
        const val OWNER_ONLY = "rwx------"

        const val NO_LIBRARY_OPEN = "The app has no library set up."

        /** How long a running command waits for the library the app switches to. */
        val SWITCH_WAIT = 30.seconds

        /** Commands run at once; a client beyond them asks again. */
        const val MAX_CLIENTS = 8

        /** Clients connected at once, those running a command included; another waits to connect. */
        const val MAX_CONNECTIONS = 32

        /**
         * This process's user: the owner of its own `/proc` entry, which is its user's id whatever
         * name that has (none, in some containers); where there is no `/proc`, the user it names.
         */
        fun ownUser(): UserPrincipal? =
            try {
                Files.getOwner(Path.of("/proc/self"))
            } catch (_: IOException) {
                byName()
            } catch (_: UnsupportedOperationException) {
                byName()
            }

        private fun byName(): UserPrincipal? =
            try {
                Path
                    .of("")
                    .fileSystem.userPrincipalLookupService
                    .lookupPrincipalByName(System.getProperty("user.name"))
            } catch (_: IOException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
    }
}
