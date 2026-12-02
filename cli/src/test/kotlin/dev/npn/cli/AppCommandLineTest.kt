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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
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
                onHandover = null,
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
                        onHandover = null,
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
                    }
                    assertEquals(0, session.count())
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
}
