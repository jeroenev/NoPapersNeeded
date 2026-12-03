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
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The command line as a client of the running app, over a real socket. */
class AppCommandLineTest {
    /** The app of [withApp]: its settings, the library it has open, and its command line. */
    private class App(
        val settings: SettingsRepositoryImpl,
        val session: MutableStateFlow<LibrarySession?>,
        val commandLine: AppCommandLine,
        private val scope: CoroutineScope,
        private val dataDir: Path,
    ) {
        private val closers = mutableListOf<suspend () -> Unit>()

        /** The library it has open. */
        val library: LibrarySession get() = checkNotNull(session.value)

        /** A session on the library in [root], closed with the app; the app has it once it is [session]'s. */
        suspend fun open(root: Path): LibrarySession {
            val deps =
                jvmSessionDeps(
                    libraryRoot = root,
                    dirs = AppDirs.forLibrary(root.toString(), dataDir.toString()),
                    scope = scope,
                    settings = SessionSettings.from(settings),
                    installationId = settings.settings.value.installationId,
                    log = NpnLog.None,
                    syncTransport = null,
                )
            return openSession(deps).also { session ->
                closers += {
                    session.close()
                    deps.closeDb()
                }
            }
        }

        suspend fun close() = closers.forEach { it() }
    }

    /**
     * [rig]'s app with the command line listening, its library open unless not [opened]; [block] runs
     * meanwhile.
     */
    private suspend fun CliRig.withApp(
        access: CliAccess,
        opened: Boolean = true,
        requestWait: Duration = 10.seconds,
        sessionWait: Duration = Duration.ZERO,
        host: Host = Host.APP,
        execute: suspend (List<String>, CliContext) -> Int = CliHost::execute,
        block: suspend (App) -> Unit,
    ) {
        allow(access)
        val settings = SettingsRepositoryImpl(NpnLog.None, paths.settingsFile.toFile())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = MutableStateFlow<LibrarySession?>(null)
        val commandLine =
            AppCommandLine(
                settings,
                session,
                install,
                NpnLog.None,
                paths,
                Dispatchers.IO,
                requestWait = requestWait,
                sessionWait = sessionWait,
                host = host,
                execute = execute,
            )
        val app = App(settings, session, commandLine, scope, paths.dataDir)
        try {
            if (opened) session.value = app.open(library)
            val listening = commandLine.start(scope)
            try {
                awaitSocket()
                block(app)
            } finally {
                listening.cancel()
            }
        } finally {
            app.close()
            scope.cancel()
        }
    }

    @Test
    fun theAppRunsTheCommandOnItsOpenLibrary() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_WRITE) { app ->
                    val bytes = CliRig.pdf("Sent through the app")
                    val imported = rig.importStdin("via-app.pdf", bytes)
                    assertEquals(0, imported.code, imported.toString())
                    val id = CliRig.sha256(bytes)
                    // The app's own session has it: the window would show it at once.
                    assertEquals(
                        id,
                        app.library.documents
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
                rig.withApp(CliAccess.READ_ONLY) { app ->
                    assertEquals(0, rig.run("list").code)
                    val refused = rig.run("rescan")
                    assertEquals(Exit.NEEDS_WRITE.code, refused.code, refused.toString())

                    app.settings.edit { it.copy(cliAccess = CliAccess.OFF) }
                    rig.awaitSocket(exists = false)
                    assertEquals(Exit.DISABLED.code, rig.run("list").code)
                }
            }
        }

    @Test
    fun aCommandDuringALibrarySwitchReadsTheLibraryItRunsOn() =
        runBlocking {
            CliRig().use { rig ->
                val other = Files.createDirectories(rig.dir.resolve("other library"))
                // Between two libraries: the first closed, the settings still naming it.
                rig.withApp(CliAccess.READ_ONLY, opened = false, sessionWait = 30.seconds) { app ->
                    val switched = app.open(other)
                    val status = async(Dispatchers.IO) { rig.run("status", "--json") }
                    delay(300)
                    // As the app switches: the new location saved, then its session published.
                    app.settings.edit { it.copy(libraryLocation = other.toString()) }
                    app.session.value = switched
                    val ran = withTimeout(30.seconds) { status.await() }
                    assertEquals(0, ran.code, ran.toString())
                    assertTrue(other.toString() in ran.out, ran.toString())
                    assertFalse(rig.library.toString() + "\"" in ran.out, ran.toString())
                }
            }
        }

    @Test
    fun anotherProtocolIsToldToRestartTheApp() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_ONLY) { _ ->
                    rig.connect().use { client ->
                        client.request(listOf("list"), protocol = PROTOCOL + 1)
                        val (type, message) = client.read()
                        assertEquals(Frame.ERR, type)
                        assertTrue("Restart the app" in message.decodeToString())
                        client.expect(Frame.EXIT)
                    }
                }
            }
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
                rig.withApp(CliAccess.READ_WRITE) { app ->
                    rig.importWaitingForStdin("x.pdf").use { client ->
                        app.settings.edit { it.copy(cliAccess = CliAccess.OFF) }
                        client.closedByTheHost()
                        // The listener is done, the import waiting for stdin with it.
                        rig.awaitSocket(exists = false)
                    }
                    assertEquals(0, app.library.count())

                    // And listens again once access is back.
                    app.settings.edit { it.copy(cliAccess = CliAccess.READ_ONLY) }
                    // A command before the socket is back finds no app, and rightly runs itself.
                    rig.awaitSocket()
                    val status = rig.run("status", "--json")
                    assertTrue("\"host\":\"APP\"" in status.out.replace(" ", ""), status.toString())
                }
            }
        }

    @Test
    fun aClientThatGoesAwayStopsItsCommand() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_WRITE) { app ->
                    rig.importWaitingForStdin("x.pdf").use { client ->
                        client.stdin(CliRig.pdf("Half sent").copyOf(100))
                    }
                    // The app is still there for the next client, and imported nothing.
                    val listed = rig.run("list", "--json")
                    assertEquals(0, listed.code, listed.toString())
                    assertEquals(0, app.library.count())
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

    @Test
    fun aClientThatGoesAwayStopsACommandThatReadsNoStdin() =
        runBlocking {
            CliRig().use { rig ->
                val command = Blocking()
                rig.withApp(CliAccess.READ_ONLY, execute = command::execute) { _ ->
                    rig.started("list").use { _ ->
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
                rig.withApp(CliAccess.READ_WRITE, execute = command::execute) { app ->
                    rig.started("list").use { _ ->
                        withTimeout(10.seconds) { command.started.receive() }
                        app.settings.edit { it.copy(cliAccess = CliAccess.READ_ONLY) }
                        withTimeout(10.seconds) { command.stopped.receive() }
                    }
                    // More access stops nothing. The listener started again: a connection may meet it
                    // between the two sockets, and asks again.
                    val again =
                        withTimeout(10.seconds) {
                            var started: RawClient? = null
                            while (started == null) {
                                started =
                                    try {
                                        rig.started("list")
                                    } catch (_: IOException) {
                                        delay(50)
                                        null
                                    }
                            }
                            started
                        }
                    again.use { _ ->
                        withTimeout(10.seconds) { command.started.receive() }
                        app.settings.edit { it.copy(cliAccess = CliAccess.READ_WRITE) }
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
                rig.withApp(CliAccess.READ_ONLY, execute = command::execute) { _ ->
                    val busy = mutableListOf<RawClient>()
                    try {
                        repeat(MAX_RUNNING) { busy += rig.started("list") }
                        val answer =
                            withTimeout(10.seconds) {
                                runInterruptible(Dispatchers.IO) {
                                    CliClient.ask(rig.paths.socket, listOf("list"), Captured(rig.dir).io, NpnLog.None)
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
                rig.withApp(CliAccess.READ_ONLY, execute = command::execute) { _ ->
                    // The open app holds the library, as it does.
                    val app = ProcessLock(rig.paths.lockFile)
                    check(app.claim() == ProcessLock.Claim.TAKEN)
                    val busy = mutableListOf<RawClient>()
                    try {
                        repeat(MAX_RUNNING) { busy += rig.started("list") }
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
                rig.withApp(CliAccess.READ_WRITE) { _ ->
                    // A comment line after the document: a few megabytes the app takes in frames.
                    val bytes = CliRig.pdf("Large") + ("\n%" + "x".repeat(3 shl 20) + "\n").toByteArray()
                    val imported = rig.importStdin("large.pdf", bytes)
                    assertEquals(0, imported.code, imported.toString())
                    assertTrue(CliRig.sha256(bytes) in imported.out, imported.toString())
                }
            }
        }

    @Test
    fun aLibraryTheAppHasNotOpenedInTimeIsBusyNotMissing() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_ONLY, opened = false, sessionWait = 300.milliseconds) { _ ->
                    val ran = rig.run("list", "--json")
                    assertEquals(Exit.BUSY.code, ran.code, ran.toString())
                    assertTrue("BUSY" in ran.err, ran.toString())
                }
            }
        }

    @Test
    fun aClientThatSaysNothingIsDropped() =
        runBlocking {
            CliRig().use { rig ->
                rig.withApp(CliAccess.READ_ONLY, requestWait = 200.milliseconds) { _ ->
                    rig.connect().use { it.closedByTheHost() }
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
                rig.withApp(CliAccess.READ_ONLY) { _ ->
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
                // Output without end, as `export … -o - | less` left at its first screen makes it.
                val endless: suspend (List<String>, CliContext) -> Int = { _, context ->
                    val chunk = ByteArray(1 shl 16)
                    while (!context.io.out.checkError()) {
                        context.io.out.write(chunk)
                        yield()
                    }
                    Exit.FAILED.code
                }
                rig.withApp(CliAccess.READ_ONLY, opened = false, host = Host.HEADLESS, execute = endless) { app ->
                    // Reads that it started, then nothing more: the socket's buffers fill.
                    rig.started("version").use { _ ->
                        delay(500)
                        assertEquals(Holder.HEADLESS, askForLibrary(rig.paths))
                        withTimeout(30.seconds) { app.commandLine.awaitCommandsDone() }
                    }
                }
            }
        }
}
