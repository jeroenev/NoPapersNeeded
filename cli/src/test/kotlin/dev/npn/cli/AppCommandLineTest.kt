package dev.npn.cli

import dev.npn.core.app.LibrarySession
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The command line as a client of the running app, over a real socket. */
class AppCommandLineTest {
    /** [rig]'s library open as the app has it, with the command line listening; [block] runs meanwhile. */
    private suspend fun CliRig.withApp(
        access: CliAccess,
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
        val listening = AppCommandLine(settings, { session }, install, NpnLog.None, paths).start(scope)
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
                    assertTrue("\"app\":true" in status.out.replace(" ", ""), status.toString())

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

    @Test
    fun aSocketNobodyListensOnIsPassedBy() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                Files.createDirectories(rig.paths.socket.parent)
                Files.write(rig.paths.socket, ByteArray(0))
                val ran = rig.run("list", "--json")
                assertEquals(0, ran.code, ran.toString())
                assertFalse("\"app\":true" in ran.out)
            }
        }
}
