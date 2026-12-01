package dev.npn.cli

import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.util.NpnLog
import dev.npn.core.util.Sensitive.Kind.PATH
import dev.npn.core.util.info
import dev.npn.core.util.runLogged
import dev.npn.core.util.sensitive
import dev.npn.core.util.warn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * The command line's host in the running app: it listens on the socket while the settings allow
 * command-line access, and runs each client's command on the app's own open session, so a command
 * changes the library exactly as a screen does and the window shows it at once.
 */
class AppCommandLine(
    private val settings: SettingsRepository,
    /** The library the app has open now, or null (no library yet, or one being switched). */
    private val session: () -> LibrarySession?,
    private val install: CliInstall,
    private val log: NpnLog,
    private val paths: CliPaths = CliPaths.default(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Listen while access is on, and stop when it is turned off, for as long as [scope] lives. */
    fun start(scope: CoroutineScope): Job =
        scope.launch(io) {
            settings.settings
                .map { it.cliAccess.enabled }
                .distinctUntilChanged()
                .collectLatest { on -> if (on) listen(this) }
        }

    private suspend fun listen(scope: CoroutineScope) {
        val socket = paths.socket
        val server = bind(socket) ?: return
        log.info("Command line: listening")
        try {
            scope.launch(io) { accept(server, scope) }
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                try {
                    server.close()
                    Files.deleteIfExists(socket)
                } catch (e: IOException) {
                    log.warn("Command line: closing the socket failed", e)
                }
            }
        }
    }

    /** The socket at [socket] in a folder only this user opens, or null (logged) where it cannot be. */
    private fun bind(socket: Path): ServerSocketChannel? =
        try {
            val folder = socket.parent
            if (!Files.isDirectory(folder)) {
                Files.createDirectories(
                    folder,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(OWNER_ONLY)),
                )
            }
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
            log.warn("Command line: this system has no Unix domain sockets", e)
            null
        }

    private fun accept(
        server: ServerSocketChannel,
        scope: CoroutineScope,
    ) {
        while (server.isOpen) {
            val channel =
                try {
                    server.accept()
                } catch (_: IOException) {
                    return
                }
            scope.launch(io) { log.runLogged("Command line: a client's command") { serve(channel) } }
        }
    }

    private suspend fun serve(channel: SocketChannel) =
        channel.use {
            val connection = Connection(channel)
            val (type, bytes) = Frame.read(connection.input)
            if (type != Frame.REQUEST) return@use
            val request = Request.decode(bytes)
            if (request.protocol != PROTOCOL) {
                val err = connection.io(Path.of("")).err
                err.println(
                    "This command line and the running app are different versions. " +
                        "Restart the app, then run the command again.",
                )
                connection.exit(Exit.FAILED.code)
                return@use
            }
            val io = connection.io(Path.of(request.cwd))
            val gate = SessionGate({ settings.settings.value.cliAccess }) { openLibrary() }
            val context = CliContext(io, settings.settings.value.cliAccess, install, gate, log, inApp = true)
            val code = CliHost.execute(request.argv, context)
            io.out.flush()
            connection.exit(code)
        }

    private fun openLibrary(): OpenLibrary {
        val open = session() ?: throw CliFailure(Exit.NO_LIBRARY, "The app has no library open.")
        val location =
            settings.settings.value.libraryLocation
                ?: throw CliFailure(Exit.NO_LIBRARY, "The app has no library open.")
        return OpenLibrary(open, Path.of(location))
    }

    private companion object {
        const val OWNER_ONLY = "rwx------"
    }
}
