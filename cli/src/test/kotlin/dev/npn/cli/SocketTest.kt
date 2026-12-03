package dev.npn.cli

import dev.npn.core.settings.CliInstall
import dev.npn.core.util.NpnLog
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The socket's frames and requests, and where the socket goes, without a socket. */
class SocketTest {
    @Test
    fun outputOfAnySizeGoesInFramesAReaderTakes() {
        val bytes = Random(7).nextBytes(Frame.MAX + 3 * Frame.CHUNK + 5)
        val wire = ByteArrayOutputStream()
        Frame.writeStream(DataOutputStream(wire), Frame.OUT, bytes)

        val input = DataInputStream(wire.toByteArray().inputStream())
        val read = ByteArrayOutputStream()
        while (input.available() > 0) {
            val (type, chunk) = Frame.read(input)
            assertEquals(Frame.OUT, type)
            assertTrue(chunk.size <= Frame.CHUNK, "a frame of ${chunk.size}")
            read.write(chunk)
        }
        assertContentEquals(bytes, read.toByteArray())
    }

    @Test
    fun stdinGoesInFramesTheAppTakesAndALargerOneIsRefused() {
        val bytes = Random(3).nextBytes(3 * Frame.STDIN_CHUNK + 1)
        val wire = ByteArrayOutputStream()
        Frame.writeStream(DataOutputStream(wire), Frame.STDIN, bytes)
        val input = DataInputStream(wire.toByteArray().inputStream())
        var frames = 0
        while (input.available() > 0) {
            assertTrue(Frame.read(input, Frame.STDIN_CHUNK).second.size <= Frame.STDIN_CHUNK)
            frames++
        }
        assertEquals(4, frames)

        fun frame(length: Int) =
            DataInputStream(
                ByteArrayOutputStream()
                    .also { bytes ->
                        DataOutputStream(bytes).use {
                            it.writeByte(Frame.STDIN.toInt())
                            it.writeInt(length)
                        }
                    }.toByteArray()
                    .inputStream(),
            )
        assertFailsWith<IOException> { Frame.read(frame(-1)) }
        assertFailsWith<IOException> { Frame.read(frame(Frame.MAX + 1)) }
        // Refused before anything is allocated for it.
        assertFailsWith<IOException> { Frame.read(frame(Frame.STDIN_CHUNK + 1), Frame.STDIN_CHUNK) }
        assertFailsWith<IOException> {
            Frame.write(DataOutputStream(ByteArrayOutputStream()), Frame.REQUEST, ByteArray(Frame.MAX + 1))
        }
    }

    @Test
    fun aRequestThatClaimsMoreThanItHoldsIsRefused() {
        val good = Request(PROTOCOL, listOf("list", "--json"), "/home").encode()
        assertEquals(listOf("list", "--json"), Request.decode(good).argv)

        fun request(body: DataOutputStream.() -> Unit) =
            ByteArrayOutputStream()
                .also { bytes ->
                    DataOutputStream(bytes).use { out ->
                        out.writeInt(PROTOCOL)
                        out.body()
                    }
                }.toByteArray()

        assertFailsWith<IOException> { Request.decode(request { writeInt(-1) }) }
        assertFailsWith<IOException> { Request.decode(request { writeInt(Int.MAX_VALUE) }) }
        assertFailsWith<IOException> {
            Request.decode(
                request {
                    writeInt(1)
                    writeInt(Int.MAX_VALUE)
                },
            )
        }
    }

    @Test
    fun aDataFolderTooDeepForASocketListensInTheRuntimeFolder() {
        val short = CliPaths(Path.of("/home/someone/.local/share/no-papers-needed"), Path.of("/s"), "/run/user/1000")
        assertEquals(Path.of("/home/someone/.local/share/no-papers-needed/cli/cli.sock"), short.socket)

        val deep = Path.of("/home/someone/" + "a-very-long-folder-name/".repeat(6) + "no-papers-needed")
        val long = CliPaths(deep, Path.of("/s"), "/run/user/1000")
        assertEquals(Path.of("/run/user/1000"), long.socket.parent.parent)
        assertTrue(
            long.socket.parent.fileName
                .toString()
                .startsWith("no-papers-needed-"),
            long.socket.toString(),
        )
        assertEquals(long.socket, CliPaths(deep, Path.of("/other"), "/run/user/1000").socket)
        // Without a runtime folder there is nowhere else: the app then logs that it cannot listen.
        assertEquals(deep.resolve("cli/cli.sock"), CliPaths(deep, Path.of("/s"), null).socket)
    }

    @Test
    fun theRuntimeFolderIsTheSameWithoutItsVariable() {
        val env = mapOf("XDG_RUNTIME_DIR" to "/run/user/1000")
        assertEquals("/run/user/1000", CliPaths.runtimeDir { env[it] })
        // A Flatpak's own folder, which its sandboxes share; the root is each sandbox's own.
        val flatpak = env + ("FLATPAK_ID" to "io.example.App")
        assertEquals("/run/user/1000/app/io.example.App", CliPaths.runtimeDir { flatpak[it] })
        // cron and su set no XDG_RUNTIME_DIR: the user's folder systemd makes, where there is one.
        val own = Path.of("/run/user/${Files.getAttribute(Path.of("/proc/self"), "unix:uid")}")
        assertEquals(own.takeIf { Files.isDirectory(it) }?.toString(), CliPaths.runtimeDir { null })
    }

    @Test
    fun aConnectionClosedBeforeTheCommandStartedIsOneToAskAgain() =
        withServer({ _, _ -> }) { socket ->
            val io = Io()
            assertEquals(null, CliClient.run(socket, listOf("list"), io.io, NpnLog.None))
            assertEquals("", io.err())
        }

    @Test
    fun aConnectionClosedOnceTheCommandStartedFailsIt() =
        withServer({ _, out -> Frame.write(out, Frame.ACCEPTED, ByteArray(0)) }) { socket ->
            val io = Io()
            assertEquals(Exit.FAILED.code, CliClient.run(socket, listOf("list"), io.io, NpnLog.None))
            assertTrue("before the command finished" in io.err(), io.err())
        }

    @Test
    fun aReaderThatEndedEndsTheCommandAsSigpipeWould() {
        val closed = Io(failure = IOException("Broken pipe"))
        withServer({ _, out ->
            Frame.write(out, Frame.ACCEPTED, ByteArray(0))
            Frame.write(out, Frame.OUT, "first line\n".toByteArray())
            // Never sent: the client is gone after the first line.
            Thread.sleep(SERVER_LINGER)
        }) { socket ->
            assertEquals(Exit.BROKEN_PIPE.code, CliClient.run(socket, listOf("list"), closed.io, NpnLog.None))
            assertEquals("", closed.err())
        }
        val full = Io(failure = IOException("No space left on device"))
        assertEquals(Exit.FAILED.code, withOutputChecked(0, full.io.also { it.out.print("x") }))
        assertTrue("No space left on device" in full.err(), full.err())
        assertEquals(Exit.PARTIAL.code, withOutputChecked(Exit.PARTIAL.code, full.io))
    }

    @Test
    fun aPipeWhoseReaderEndedIsKnownInAnyLanguage() {
        // As glibc words EPIPE in French: what the message says decides nothing on a pipe.
        val french = Io(failure = IOException("Relais brisé (pipe)"), pipe = true)
        assertEquals(Exit.BROKEN_PIPE.code, withOutputChecked(0, french.io.also { it.out.print("x") }))
        assertEquals("", french.err())
        // Not a pipe: said, whatever it says.
        val file = Io(failure = IOException("Relais brisé (pipe)"))
        assertEquals(Exit.FAILED.code, withOutputChecked(0, file.io.also { it.out.print("x") }))

        val links = Files.createTempDirectory("npn-fd")
        try {
            Files.createSymbolicLink(links.resolve("1"), Path.of("pipe:[4026]"))
            Files.createSymbolicLink(links.resolve("2"), Path.of("socket:[4027]"))
            Files.createSymbolicLink(links.resolve("3"), Path.of("/dev/pts/0"))
            assertTrue(CliIo.isPipe(links.resolve("1")))
            assertTrue(CliIo.isPipe(links.resolve("2")))
            assertEquals(false, CliIo.isPipe(links.resolve("3")))
            assertEquals(false, CliIo.isPipe(links.resolve("missing")))
        } finally {
            links.toFile().deleteRecursively()
        }
    }

    /** A client's streams; stdout fails with [failure] where one is given. */
    private class Io(
        failure: IOException? = null,
        pipe: Boolean = false,
    ) {
        private val err = ByteArrayOutputStream()
        private val stdout =
            WatchedOutput(
                object : OutputStream() {
                    override fun write(b: Int) {
                        failure?.let { throw it }
                    }
                },
            )
        val io =
            CliIo(
                PrintStream(stdout, false, Charsets.UTF_8),
                PrintStream(err, true, Charsets.UTF_8),
                ByteArray(0).inputStream(),
                Path.of("/"),
                stdout::failure,
                pipe,
            )

        fun err() = err.toString(Charsets.UTF_8)
    }

    /** A socket whose one connection reads the request, gets [answer], and is closed. */
    private fun withServer(
        answer: (DataInputStream, DataOutputStream) -> Unit,
        block: (Path) -> Unit,
    ) {
        val dir = Files.createTempDirectory("npn-sock")
        val socket = dir.resolve("cli.sock")
        try {
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                server.bind(UnixDomainSocketAddress.of(socket))
                val serving =
                    thread {
                        server.accept().use { channel ->
                            val input = DataInputStream(Channels.newInputStream(channel))
                            val out = DataOutputStream(Channels.newOutputStream(channel))
                            assertEquals(Frame.REQUEST, Frame.read(input).first)
                            try {
                                answer(input, out)
                            } catch (_: IOException) {
                                // The client went first.
                            }
                        }
                    }
                block(socket)
                serving.join()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private companion object {
        const val SERVER_LINGER = 2_000L
    }

    @Test
    fun theInvocationIsOneWordToTheShell() {
        assertEquals("/opt/npn/bin/no-papers-needed", CliInstall.shellQuoted("/opt/npn/bin/no-papers-needed"))
        assertEquals("'/home/me/My Apps/npn.AppImage'", CliInstall.shellQuoted("/home/me/My Apps/npn.AppImage"))
        assertEquals("'/tmp/it'\\''s'", CliInstall.shellQuoted("/tmp/it's"))
        val detected = CliInstall.detect("1.0", env = { if (it == "APPIMAGE") "/home/me/My Apps/n.AppImage" else null })
        assertEquals("'/home/me/My Apps/n.AppImage'", detected.invocation)
    }

    @Test
    fun aFlatpakStartsTheAppInTheBackgroundFromItsLauncherInTheSandbox() {
        val launcher = "/app/lib/no-papers-needed/bin/no-papers-needed"
        val detected =
            CliInstall.detect(
                "1.0",
                env = { if (it == "FLATPAK_ID") "io.example.App" else null },
                property = { if (it == "jpackage.app-path") launcher else null },
            )
        assertEquals("flatpak run io.example.App", detected.invocation)
        // In a session of its own (ProcessLauncher), it outlives the command's sandbox.
        assertEquals(listOf(launcher), detected.relaunch)
        val unnamed = CliInstall.detect("1.0", env = { if (it == "FLATPAK_ID") "io.example.App" else null })
        assertEquals(listOf("/app/bin/no-papers-needed"), unnamed.relaunch)
    }
}
