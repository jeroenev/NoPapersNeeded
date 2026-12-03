package dev.npn.cli

import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.CliInstall
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.util.NpnLog
import dev.npn.core.util.Sensitive.Kind.PATH
import dev.npn.core.util.info
import dev.npn.core.util.runLogged
import dev.npn.core.util.sensitive
import dev.npn.core.util.warn
import jdk.net.ExtendedSocketOptions
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.flow.combine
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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
 *
 * It answers a handover ([Frame.HANDOVER]) with which host it is: the open app keeps the library;
 * the app in the background stops taking commands ([stopTaking]), and goes on answering until its
 * host lets the library go, so whoever has the library is the one that answers.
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
    /** Why the library did not open, once the app in the background knows it does not. */
    private val failure: StateFlow<CliFailure?> = MutableStateFlow(null),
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
    )

    private val served = MutableStateFlow(0)

    /** How many clients are connected now: the background host's idle clock runs while none is. */
    internal val clients: StateFlow<Int> = served.asStateFlow()

    private val runningNow = MutableStateFlow(0)

    /** The connections of the commands that run now, for [abortCommands]. */
    private val runningConnections = ConcurrentHashMap.newKeySet<Connection>()

    private val stopped = CompletableDeferred<Unit>()

    /** Complete once this host takes no more commands: a handover, or its host is ending. */
    internal val stopping: Deferred<Unit> get() = stopped

    /**
     * Take no more commands: a client is closed before its command starts, and asks again. Those
     * running go on; once each is done, [awaitCommandsDone] returns. Under the lock [admit] takes,
     * so a command is either admitted before this and counted, or refused.
     */
    internal fun stopTaking() =
        synchronized(stopped) {
            stopped.complete(Unit)
        }

    /** Count a command that starts now, unless this host takes no more. */
    private fun admit(): Boolean =
        synchronized(stopped) {
            if (stopped.isCompleted) return false
            runningNow.update { count -> count + 1 }
            true
        }

    /** Return once no command runs; after [stopTaking], none starts after that either. */
    internal suspend fun awaitCommandsDone() {
        runningNow.first { it == 0 }
    }

    /** End every command running now, as their clients going away would: its host is ending. */
    internal fun abortCommands() = runningConnections.forEach { it.abort() }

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
     * After [stopTaking], a client is still answered, but its command never starts. False when there
     * is no socket to listen on (logged).
     */
    internal suspend fun listen(): Boolean {
        val socket = paths.socket
        val server = bind(socket) ?: return false
        log.info("Command line: listening")
        try {
            coroutineScope {
                // Closing the socket is what ends a blocked accept(): an interrupt does not, for a
                // Unix domain socket. So cancelling the listener closes it.
                val closer =
                    launch {
                        try {
                            awaitCancellation()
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

    /**
     * Take clients until the socket closes, each served in a coroutine of its own under this one. A
     * client is taken at once, so a handover is read while every command slot is busy; at most
     * [MAX_CONNECTIONS] wait to say what they want.
     */
    private suspend fun accept(server: ServerSocketChannel) =
        coroutineScope {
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
                launch(io) { log.runLogged("Command line: a client's command") { serve(channel, runs) } }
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
    ) = channel.use {
        if (!fromThisUser(channel)) return@use
        val connection = Connection(channel) { stopped.isCompleted }
        // A client that connects and says nothing is dropped, not waited for.
        val opening = withTimeoutOrNull(requestWait) { runInterruptible(io) { connection.opening() } }
        val request =
            when (opening) {
                null -> {
                    log.info("Command line: a client sent no request in time")
                    return@use
                }

                Opening.Handover -> {
                    handover(connection)
                    return@use
                }

                is Opening.Run -> {
                    opening.request
                }
            }
        if (request.protocol != PROTOCOL) {
            otherProtocol(connection)
            return@use
        }
        // As many commands run as there are slots: this client asks again in a moment, as nothing ran.
        if (!runs.tryAcquire()) {
            log.info("Command line: every command slot is busy; a client asks again")
            return@use
        }
        try {
            when (awaitLibrary(connection, request)) {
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
            if (!admit()) return@use
            try {
                runningConnections.add(connection)
                connection.accept()
                run(connection, request)
            } finally {
                runningConnections.remove(connection)
                runningNow.update { count -> count - 1 }
            }
        } finally {
            runs.release()
        }
    }

    /**
     * Say which host this is to the app that starts. The app in the background takes no more
     * commands then, and its host hands the library over once those it runs are done.
     */
    private fun handover(connection: Connection) {
        if (host == Host.HEADLESS) {
            if (!stopped.isCompleted) log.info("Command line: the app asked for the library; handing it over")
            stopTaking()
            connection.holder(Holder.HEADLESS)
        } else {
            log.info("Command line: another app started, and is told this one is open")
            connection.holder(Holder.APP)
        }
    }

    /**
     * A client of another build. The open app asks the user to restart it. The app in the background,
     * which nobody sees, quits instead, so that the client starts its own build's: the client finds
     * it handing over, and asks again.
     */
    private fun otherProtocol(connection: Connection) {
        if (host == Host.HEADLESS) {
            log.info("Command line: a command of another version; the app in the background quits for it")
            stopTaking()
            return
        }
        connection.io(Path.of("")).err.println(
            "This command line and the running app are different versions. " +
                "Restart the app, then run the command again.",
        )
        connection.exit(Exit.FAILED.code)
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
    ): Wait {
        val waits =
            session.value == null &&
                failure.value == null &&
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
                // Opened, or known not to open: the command then says why (`status` too).
                val settled =
                    async { combine(session, failure) { open, failed -> open ?: failed }.filterNotNull().first() }
                withTimeoutOrNull(sessionWait) {
                    select {
                        settled.onAwait {}
                        stopped.onAwait {}
                    }
                }
                notice.cancel()
                settled.cancel()
            }
        }
        return when {
            stopped.isCompleted -> Wait.STOPPED
            waits && session.value == null && failure.value == null -> Wait.TIMED_OUT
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
        // Once handed over, a client that reads none of the output keeps the app waiting only so long.
        val stall =
            launch {
                while (true) {
                    delay(STALL_LOOK)
                    if (connection.stalledAfterHandover()) {
                        log.info("Command line: the client reads none of the output; its command stops")
                        connection.abort()
                        break
                    }
                }
            }
        command.join()
        stall.cancel()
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
            unavailable()?.let { throw it }
            // Waited for before the command started (awaitLibrary); gone again only in a switch.
            val open =
                session.value
                    ?: withTimeoutOrNull(minOf(sessionWait, SWITCH_WAIT)) { session.filterNotNull().first() }
                    ?: throw CliFailure(Exit.BUSY, notOpenYet())
            val location = settings.settings.value.libraryLocation ?: continue
            if (session.value === open) return OpenLibrary(open, Path.of(location))
        }
    }

    /** Why no library can be had: it did not open (the app in the background), or none is set up. */
    private fun unavailable(): CliFailure? =
        failure.value
            ?: CliFailure(Exit.NO_LIBRARY, NO_LIBRARY_OPEN).takeIf { settings.settings.value.libraryLocation == null }

    private companion object {
        const val OWNER_ONLY = "rwx------"

        const val NO_LIBRARY_OPEN = "The app has no library set up."

        /** How long a running command waits for the library the app switches to. */
        val SWITCH_WAIT = 30.seconds

        /** How often a command's client is checked for reading its output, once handed over. */
        val STALL_LOOK = 200.milliseconds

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
