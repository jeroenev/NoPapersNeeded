package dev.npn.cli

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Path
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
        Frame.write(DataOutputStream(wire), Frame.OUT, bytes)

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
    fun theInvocationIsOneWordToTheShell() {
        assertEquals("/opt/npn/bin/no-papers-needed", CliInstall.shellQuoted("/opt/npn/bin/no-papers-needed"))
        assertEquals("'/home/me/My Apps/npn.AppImage'", CliInstall.shellQuoted("/home/me/My Apps/npn.AppImage"))
        assertEquals("'/tmp/it'\\''s'", CliInstall.shellQuoted("/tmp/it's"))
        val detected = CliInstall.detect("1.0", env = { if (it == "APPIMAGE") "/home/me/My Apps/n.AppImage" else null })
        assertEquals("'/home/me/My Apps/n.AppImage'", detected.invocation)
    }
}
