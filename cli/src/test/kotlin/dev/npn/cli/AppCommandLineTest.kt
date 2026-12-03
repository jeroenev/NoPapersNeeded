package dev.npn.cli

import dev.npn.core.app.LibraryFilter
import dev.npn.core.app.LibrarySession
import dev.npn.core.app.LibrarySort
import dev.npn.core.app.jvmSessionDeps
import dev.npn.core.app.openSession
import dev.npn.core.settings.AppDirs
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.SessionSettings
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The command line as a client of the running app, over a real socket. */
class AppCommandLineTest {
    /** [rig]'s library open as the app has it, with the command line listening; [block] runs meanwhile. */
    private suspend fun CliRig.withApp(
        access: CliAccess,
        requestWait: Duration = 10.seconds,
        execute: suspend (List<String>, CliContext) -> Int = CliHost::execute,
        block: suspend (SettingsRepositoryImpl, LibrarySession) -> Unit,
    ) {
        allow(access)
        val settings = SettingsRepositoryImpl(NpnLog.None, paths.settingsFile.toFile())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val deps =
            jvmSessionDeps(
                libraryRoot = library,
                dirs = AppDirs.forLibrary(library.toString(), paths.dataDir.toString()),
                scope = scope,
                settings = SessionSettings.from(settings),
                installationId = settings.settings.value.installationId,
                log = NpnLog.None,
                syncTransport = null,
            )
        val session = openSession(deps)
        val listening =
            AppCommandLine(
                settings,
                MutableStateFlow(session),
                install,
                NpnLog.None,
                paths,
                Dispatchers.IO,
                requestWait = requestWait,
                sessionWait = Duration.ZERO,
                host = Host.APP,
                execute = execute,
            ).start(scope)
        try {
            awaitSocket(exists = true)
            block(settings, session)
        } finally {
            listening.cancel()
            session.close()
            deps.closeDb()
            scope.cancel()
        }
    }

    private suspend fun CliRig.awaitSocket(exists: Boolean) =
        withTimeout(10.seconds) { while (Files.exists(paths.socket) != exists) delay(20) }

    @Test
    fun theAppRunsTheCommandOnItsOpenLibrary() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_WRITE) { _, session ->
                    val bytes = CliRig.pdf("Sent through the app")
                    val imported = rig.run("import", "--name", "via-app.pdf", "-", "--json", stdin = bytes)
                    assertEquals(0, imported.code, imported.toString())
                    val id = CliRig.sha256(bytes)
                    // The app's own session has it: the window would show it at once.
                    assertEquals(
                        id,
                        session.documents
                            .observeDoc(id)
                            .first()
                            ?.doc
                            ?.docId,
                    )

                    val status = rig.run("status", "--json")
                    assertTrue("\"host\":\"APP\"" in status.out.replace(" ", ""), status.toString())

                    val exported = rig.run("export", id, "-o", "-")
                    assertEquals(id, CliRig.sha256(exported.outBytes))
                }
            }
        }

    @Test
    fun theAppKeepsToItsModeAndStopsListeningWhenTurnedOff() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_ONLY) { settings, _ ->
                    assertEquals(0, rig.run("list").code)
                    val refused = rig.run("rescan")
                    assertEquals(Exit.NEEDS_WRITE.code, refused.code, refused.toString())

                    settings.edit { it.copy(cliAccess = CliAccess.OFF) }
                    rig.awaitSocket(exists = false)
                    assertEquals(Exit.DISABLED.code, rig.run("list").code)
                }
            }
        }

    @Test
    fun aCommandDuringALibrarySwitchReadsTheLibraryItRunsOn() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                val other = Files.createDirectories(rig.dir.resolve("other library"))
                val settings = SettingsRepositoryImpl(NpnLog.None, rig.paths.settingsFile.toFile())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val deps =
                    jvmSessionDeps(
                        libraryRoot = other,
                        dirs = AppDirs.forLibrary(other.toString(), rig.paths.dataDir.toString()),
                        scope = scope,
                        settings = SessionSettings.from(settings),
                        installationId = settings.settings.value.installationId,
                        log = NpnLog.None,
                        syncTransport = null,
                    )
                val switched = openSession(deps)
                // Between two libraries: the first closed, the settings still naming it.
                val session = MutableStateFlow<LibrarySession?>(null)
                val listening =
                    AppCommandLine(
                        settings,
                        session,
                        rig.install,
                        NpnLog.None,
                        rig.paths,
                        Dispatchers.IO,
                        requestWait = 10.seconds,
                        sessionWait = 30.seconds,
                        host = Host.APP,
                    ).start(scope)
                try {
                    rig.awaitSocket(exists = true)
                    val status = async(Dispatchers.IO) { rig.run("status", "--json") }
                    delay(300)
                    // As the app switches: the new location saved, then its session published.
                    settings.edit { it.copy(libraryLocation = other.toString()) }
                    session.value = switched
                    val ran = withTimeout(30.seconds) { status.await() }
                    assertEquals(0, ran.code, ran.toString())
                    assertTrue(other.toString() in ran.out, ran.toString())
                    assertFalse(rig.library.toString() + "\"" in ran.out, ran.toString())
                } finally {
                    listening.cancel()
                    switched.close()
                    deps.closeDb()
                    scope.cancel()
                }
            }
        }

    @Test
    fun anotherProtocolIsToldToRestartTheApp() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_ONLY) { _, _ ->
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        channel.connect(UnixDomainSocketAddress.of(rig.paths.socket))
                        val out = DataOutputStream(Channels.newOutputStream(channel))
                        val input = DataInputStream(Channels.newInputStream(channel))
                        Frame.write(out, Frame.REQUEST, Request(PROTOCOL + 1, listOf("list"), "/").encode())
                        val (type, message) = Frame.read(input)
                        assertEquals(Frame.ERR, type)
                        assertTrue("Restart the app" in message.decodeToString())
                        assertEquals(Frame.EXIT, Frame.read(input).first)
                    }
                }
            }
        }

    /** A connection to [rig]'s app that has asked for `import -` and been asked for its stdin. */
    private fun CliRig.importWaitingForStdin(channel: SocketChannel): DataInputStream {
        channel.connect(UnixDomainSocketAddress.of(paths.socket))
        val out = DataOutputStream(Channels.newOutputStream(channel))
        val input = DataInputStream(Channels.newInputStream(channel))
        Frame.write(out, Frame.REQUEST, Request(PROTOCOL, listOf("import", "--name", "x.pdf", "-"), "/").encode())
        assertEquals(Frame.ACCEPTED, Frame.read(input).first)
        assertEquals(Frame.NEED_STDIN, Frame.read(input).first)
        return input
    }

    /** What the client reads next: the app closing the connection, an [EOFException]. */
    private suspend fun DataInputStream.closedByTheApp() =
        assertFailsWith<EOFException> {
            withTimeout(10.seconds) { runInterruptible(Dispatchers.IO) { Frame.read(this@closedByTheApp) } }
        }

    private companion object {
        /** The commands an app runs at once ([AppCommandLine]'s). */
        const val MAX_RUNNING = 8
    }

    private suspend fun LibrarySession.count() = documents.observeDocuments(LibraryFilter(), LibrarySort()).first().size

    @Test
    fun turningAccessOffStopsACommandStillRunning() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_WRITE) { settings, session ->
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        val input = rig.importWaitingForStdin(channel)
                        settings.edit { it.copy(cliAccess = CliAccess.OFF) }
                        input.closedByTheApp()
                        // The listener is done, the import waiting for stdin with it.
                        rig.awaitSocket(exists = false)
                    }
                    assertEquals(0, session.count())

                    // And listens again once access is back.
                    settings.edit { it.copy(cliAccess = CliAccess.READ_ONLY) }
                    // A command before the socket is back finds no app, and rightly runs itself.
                    rig.awaitSocket(exists = true)
                    val status = rig.run("status", "--json")
                    assertTrue("\"host\":\"APP\"" in status.out.replace(" ", ""), status.toString())
                }
            }
        }

    @Test
    fun aClientThatGoesAwayStopsItsCommand() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_WRITE) { _, session ->
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        rig.importWaitingForStdin(channel)
                        Frame.write(
                            DataOutputStream(Channels.newOutputStream(channel)),
                            Frame.STDIN,
                            CliRig.pdf("Half sent").copyOf(100),
                        )
                    }
                    // The app is still there for the next client, and imported nothing.
                    val listed = rig.run("list", "--json")
                    assertEquals(0, listed.code, listed.toString())
                    assertEquals(0, session.count())
                }
            }
        }

    /** A command that runs until it is stopped, saying when it starts and when it stopped. */
    private class Blocking {
        val started = Channel<Unit>(Channel.UNLIMITED)
        val stopped = Channel<Unit>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()

        suspend fun execute(
            @Suppress("UNUSED_PARAMETER") argv: List<String>,
            @Suppress("UNUSED_PARAMETER") context: CliContext,
        ): Int {
            started.send(Unit)
            try {
                release.await()
            } finally {
                stopped.trySend(Unit)
            }
            return 0
        }
    }

    /** A raw client of [rig]'s app that asked for `list` and was told it starts. */
    private fun CliRig.started(channel: SocketChannel): DataInputStream {
        channel.connect(UnixDomainSocketAddress.of(paths.socket))
        val out = DataOutputStream(Channels.newOutputStream(channel))
        val input = DataInputStream(Channels.newInputStream(channel))
        Frame.write(out, Frame.REQUEST, Request(PROTOCOL, listOf("list"), "/").encode())
        assertEquals(Frame.ACCEPTED, Frame.read(input).first)
        return input
    }

    @Test
    fun aClientThatGoesAwayStopsACommandThatReadsNoStdin() =
        runBlocking {
            CliRig().use { rig ->
                val command = Blocking()
                rig.withApp(CliAccess.READ_ONLY, execute = command::execute) { _, _ ->
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        rig.started(channel)
                        withTimeout(10.seconds) { command.started.receive() }
                    }
                    withTimeout(10.seconds) { command.stopped.receive() }
                }
            }
        }

    @Test
    fun lessAccessStopsTheCommandsStartedUnderMore() =
        runBlocking {
            CliRig().use { rig ->
                val command = Blocking()
                rig.withApp(CliAccess.READ_WRITE, execute = command::execute) { settings, _ ->
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        rig.started(channel)
                        withTimeout(10.seconds) { command.started.receive() }
                        settings.edit { it.copy(cliAccess = CliAccess.READ_ONLY) }
                        withTimeout(10.seconds) { command.stopped.receive() }
                    }
                    // More access stops nothing. The listener started again: a connection may meet it
                    // between the two sockets, and asks again.
                    val again =
                        withTimeout(10.seconds) {
                            var connected: SocketChannel? = null
                            while (connected == null) {
                                val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
                                try {
                                    rig.started(channel)
                                    connected = channel
                                } catch (_: IOException) {
                                    channel.close()
                                    delay(50)
                                }
                            }
                            connected
                        }
                    again.use {
                        withTimeout(10.seconds) { command.started.receive() }
                        settings.edit { it.copy(cliAccess = CliAccess.READ_WRITE) }
                        delay(500)
                        assertTrue(command.stopped.tryReceive().isFailure)
                        command.release.complete(Unit)
                    }
                }
            }
        }

    @Test
    fun aClientBeyondTheCommandsRunningAsksAgainAndAHandoverStillGetsThrough() =
        runBlocking {
            CliRig().use { rig ->
                val command = Blocking()
                rig.withApp(CliAccess.READ_ONLY, execute = command::execute) { _, _ ->
                    val busy = List(MAX_RUNNING) { SocketChannel.open(StandardProtocolFamily.UNIX) }
                    try {
                        busy.forEach { rig.started(it) }
                        val io =
                            CliIo(
                                PrintStream(ByteArrayOutputStream()),
                                PrintStream(ByteArrayOutputStream()),
                                ByteArray(0).inputStream(),
                                rig.dir,
                            )
                        val answer =
                            withTimeout(10.seconds) {
                                runInterruptible(Dispatchers.IO) {
                                    CliClient.ask(rig.paths.socket, listOf("list"), io, NpnLog.None)
                                }
                            }
                        assertEquals(Answer.Later, answer)
                        // The app that starts meanwhile is told this one is open.
                        assertEquals(Holder.APP, askForLibrary(rig.paths))
                    } finally {
                        command.release.complete(Unit)
                        busy.forEach { it.close() }
                    }
                }
            }
        }

    @Test
    fun aCommandBeyondTheOpenAppsSlotsWaitsForItInsteadOfBeingToldToCloseIt() =
        runBlocking {
            CliRig().use { rig ->
                val command = Blocking()
                rig.withApp(CliAccess.READ_ONLY, execute = command::execute) { _, _ ->
                    // The open app holds the library, as it does.
                    val app = InstanceLock(rig.paths.lockFile)
                    check(app.claim() == InstanceLock.Claim.TAKEN)
                    val busy = List(MAX_RUNNING) { SocketChannel.open(StandardProtocolFamily.UNIX) }
                    try {
                        busy.forEach { rig.started(it) }
                        // An install that can start the app in the background (deb, rpm, AppImage).
                        val ninth =
                            async(Dispatchers.IO) {
                                rig.run("list", launcher = { error("The app is open: nothing to start") })
                            }
                        // The eight end after the 10 s an app that does not answer is given.
                        delay(11.seconds)
                        command.release.complete(Unit)
                        val ran = withTimeout(30.seconds) { ninth.await() }
                        assertEquals(0, ran.code, ran.toString())
                    } finally {
                        command.release.complete(Unit)
                        busy.forEach { it.close() }
                        app.release()
                    }
                }
            }
        }

    @Test
    fun stdinLargerThanTheAppBuffersArrivesWhole() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_WRITE) { _, _ ->
                    // A comment line after the document: a few megabytes the app takes in frames.
                    val bytes = CliRig.pdf("Large") + ("\n%" + "x".repeat(3 shl 20) + "\n").toByteArray()
                    val imported = rig.run("import", "--name", "large.pdf", "-", "--json", stdin = bytes)
                    assertEquals(0, imported.code, imported.toString())
                    assertTrue(CliRig.sha256(bytes) in imported.out, imported.toString())
                }
            }
        }

    @Test
    fun aLibraryTheAppHasNotOpenedInTimeIsBusyNotMissing() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                val settings = SettingsRepositoryImpl(NpnLog.None, rig.paths.settingsFile.toFile())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val listening =
                    AppCommandLine(
                        settings,
                        MutableStateFlow(null),
                        rig.install,
                        NpnLog.None,
                        rig.paths,
                        Dispatchers.IO,
                        requestWait = 10.seconds,
                        sessionWait = 300.milliseconds,
                        host = Host.APP,
                    ).start(scope)
                try {
                    rig.awaitSocket(exists = true)
                    val ran = rig.run("list", "--json")
                    assertEquals(Exit.BUSY.code, ran.code, ran.toString())
                    assertTrue("BUSY" in ran.err, ran.toString())
                } finally {
                    listening.cancel()
                    scope.cancel()
                }
            }
        }

    @Test
    fun aClientThatSaysNothingIsDropped() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_ONLY, requestWait = 200.milliseconds) { _, _ ->
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        channel.connect(UnixDomainSocketAddress.of(rig.paths.socket))
                        DataInputStream(Channels.newInputStream(channel)).closedByTheApp()
                    }
                    assertEquals(0, rig.run("list").code)
                }
            }
        }

    @Test
    fun theSocketFolderIsMadeTheUsersAlone() =
        runBlocking {
            CliRig().use { rig ->
                Files.createDirectories(rig.paths.socket.parent)
                Files.setPosixFilePermissions(rig.paths.socket.parent, PosixFilePermissions.fromString("rwxr-xr-x"))
                rig.withApp(CliAccess.READ_ONLY) { _, _ ->
                    assertEquals(
                        "rwx------",
                        PosixFilePermissions.toString(Files.getPosixFilePermissions(rig.paths.socket.parent)),
                    )
                }
            }
        }

    @Test
    fun aSocketNobodyListensOnIsPassedBy() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                Files.createDirectories(rig.paths.socket.parent)
                Files.write(rig.paths.socket, ByteArray(0))
                val ran = rig.run("list", "--json")
                assertEquals(0, ran.code, ran.toString())
                assertFalse("\"host\":\"APP\"" in ran.out.replace(" ", ""))
            }
        }

    @Test
    fun aClientThatReadsNoneOfItsOutputHoldsAHandoverUpOnlySoLong() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                val settings = SettingsRepositoryImpl(NpnLog.None, rig.paths.settingsFile.toFile())
                // Output without end, as `export … -o - | less` left at its first screen makes it.
                val endless: suspend (List<String>, CliContext) -> Int = { _, context ->
                    val chunk = ByteArray(1 shl 16)
                    while (!context.io.out.checkError()) {
                        context.io.out.write(chunk)
                        yield()
                    }
                    Exit.FAILED.code
                }
                val commandLine =
                    AppCommandLine(
                        settings,
                        MutableStateFlow(null),
                        rig.install,
                        NpnLog.None,
                        rig.paths,
                        Dispatchers.IO,
                        requestWait = 10.seconds,
                        sessionWait = Duration.ZERO,
                        host = Host.HEADLESS,
                        execute = endless,
                    )
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                scope.async { commandLine.listen() }
                try {
                    rig.awaitSocket(exists = true)
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        channel.connect(UnixDomainSocketAddress.of(rig.paths.socket))
                        val out = DataOutputStream(Channels.newOutputStream(channel))
                        Frame.write(out, Frame.REQUEST, Request(PROTOCOL, listOf("version"), "/").encode())
                        // Reads that it started, then nothing more: the socket's buffers fill.
                        assertEquals(
                            Frame.ACCEPTED,
                            Frame.read(DataInputStream(Channels.newInputStream(channel))).first,
                        )
                        delay(500)

                        assertEquals(Holder.HEADLESS, askForLibrary(rig.paths))
                        withTimeout(30.seconds) { commandLine.awaitCommandsDone() }
                    }
                } finally {
                    scope.cancel()
                }
            }
        }
}
