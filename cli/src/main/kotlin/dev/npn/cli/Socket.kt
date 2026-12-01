package dev.npn.cli

import dev.npn.core.util.NpnLog
import dev.npn.core.util.warn
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Path

// How a command line reaches the running app: over a Unix domain socket in a folder only the user
// can open, in frames of [type][length][bytes]. The client sends its arguments and working folder;
// the app runs the command on its own session and sends back stdout, stderr and the exit code, and
// asks for stdin only when a command reads it (an `import -`, ids on `-`), so a command that does not
// never waits on a terminal.

/** Raised with every change to the frames below; a client and an app that disagree say so and stop. */
internal const val PROTOCOL = 1

internal object Frame {
    /** Client to app: the request (protocol, arguments, working folder). */
    const val REQUEST: Byte = 'Q'.code.toByte()

    /** Client to app: stdin bytes; an empty one is the end of stdin. */
    const val STDIN: Byte = 'I'.code.toByte()

    /** App to client: bytes for stdout. */
    const val OUT: Byte = 'O'.code.toByte()

    /** App to client: bytes for stderr. */
    const val ERR: Byte = 'E'.code.toByte()

    /** App to client: the command reads stdin; send it. */
    const val NEED_STDIN: Byte = 'N'.code.toByte()

    /** App to client: the command is done; four bytes of exit code follow. */
    const val EXIT: Byte = 'X'.code.toByte()

    private const val MAX = 1 shl 24

    /** One frame onto [out], whole, so two threads writing frames never interleave their bytes. */
    fun write(
        out: DataOutputStream,
        type: Byte,
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size,
    ) = synchronized(out) {
        out.writeByte(type.toInt())
        out.writeInt(length)
        out.write(bytes, offset, length)
        out.flush()
    }

    /** The next frame from [input]: its type and its bytes. */
    fun read(input: DataInputStream): Pair<Byte, ByteArray> {
        val type = input.readByte()
        val length = input.readInt()
        if (length !in 0..MAX) throw IOException("A frame of $length bytes")
        return type to ByteArray(length).also { input.readFully(it) }
    }
}

/** What a client asks: its arguments and the folder it runs in. */
internal class Request(
    val protocol: Int,
    val argv: List<String>,
    val cwd: String,
) {
    fun encode(): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(protocol)
            out.writeInt(argv.size)
            argv.forEach { out.writeText(it) }
            out.writeText(cwd)
        }
        return bytes.toByteArray()
    }

    companion object {
        /** A request; one of another [protocol] holds nothing else, as this build cannot read it. */
        fun decode(bytes: ByteArray): Request {
            val input = DataInputStream(bytes.inputStream())
            val protocol = input.readInt()
            if (protocol != PROTOCOL) return Request(protocol, emptyList(), "")
            val argv = List(input.readInt()) { input.readText() }
            return Request(protocol, argv, input.readText())
        }

        private fun DataOutputStream.writeText(text: String) {
            val bytes = text.encodeToByteArray()
            writeInt(bytes.size)
            write(bytes)
        }

        private fun DataInputStream.readText(): String = ByteArray(readInt()).also { readFully(it) }.decodeToString()
    }
}

/** An [OutputStream] that sends what is written to it as frames of [type]. */
internal class FrameOutputStream(
    private val out: DataOutputStream,
    private val type: Byte,
) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        if (len > 0) Frame.write(out, type, b, off, len)
    }
}

/**
 * The client's stdin, as the app reads it: nothing is asked of the client until a command first
 * reads, then the client's stdin arrives in frames until an empty one ends it.
 */
internal class RemoteStdin(
    private val input: DataInputStream,
    private val out: DataOutputStream,
) : InputStream() {
    private var asked = false
    private var ended = false
    private var chunk = ByteArray(0)
    private var at = 0

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE_MASK
    }

    @Synchronized
    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        if (len == 0) return 0
        while (at >= chunk.size) {
            if (ended) return -1
            if (!asked) {
                asked = true
                Frame.write(out, Frame.NEED_STDIN, ByteArray(0))
            }
            val (type, bytes) = Frame.read(input)
            if (type != Frame.STDIN) throw IOException("Expected stdin from the client")
            if (bytes.isEmpty()) ended = true
            chunk = bytes
            at = 0
        }
        val n = minOf(len, chunk.size - at)
        System.arraycopy(chunk, at, b, off, n)
        at += n
        return n
    }

    private companion object {
        const val BYTE_MASK = 0xFF
    }
}

/**
 * The client half: hands [argv] to the app listening at [socket] and relays its answer onto [io].
 * Returns the command's exit code, or null when no app answers there, so the caller runs the command
 * itself.
 */
internal object CliClient {
    fun run(
        socket: Path,
        argv: List<String>,
        io: CliIo,
        log: NpnLog,
    ): Int? {
        val channel =
            try {
                SocketChannel.open(StandardProtocolFamily.UNIX).apply { connect(UnixDomainSocketAddress.of(socket)) }
            } catch (_: IOException) {
                // No socket, or one an app that ended left behind.
                return null
            } catch (_: UnsupportedOperationException) {
                return null
            }
        return channel.use {
            val input = DataInputStream(Channels.newInputStream(channel).buffered())
            val out = DataOutputStream(Channels.newOutputStream(channel).buffered())
            try {
                Frame.write(out, Frame.REQUEST, Request(PROTOCOL, argv, io.cwd.toString()).encode())
                relay(input, out, io)
            } catch (e: IOException) {
                log.warn("Command line: the app's connection broke", e)
                io.err.println("The connection to the app broke before the command finished: ${e.message}")
                Exit.FAILED.code
            }
        }
    }

    private fun relay(
        input: DataInputStream,
        out: DataOutputStream,
        io: CliIo,
    ): Int {
        while (true) {
            val (type, bytes) =
                try {
                    Frame.read(input)
                } catch (_: EOFException) {
                    io.err.println("The app closed the connection before the command finished.")
                    return Exit.FAILED.code
                }
            when (type) {
                Frame.OUT -> io.out.write(bytes)
                Frame.ERR -> io.err.write(bytes)
                Frame.NEED_STDIN -> sendStdin(io.stdin, out)
                Frame.EXIT -> return DataInputStream(bytes.inputStream()).readInt().also { io.out.flush() }
                else -> throw IOException("An unknown frame from the app")
            }
        }
    }

    /** All of stdin, from a thread of its own so the app's output keeps flowing meanwhile. */
    private fun sendStdin(
        stdin: InputStream,
        out: DataOutputStream,
    ) {
        Thread {
            try {
                val buffer = ByteArray(STDIN_CHUNK)
                while (true) {
                    val n = stdin.read(buffer)
                    if (n < 0) break
                    if (n > 0) Frame.write(out, Frame.STDIN, buffer, 0, n)
                }
                Frame.write(out, Frame.STDIN, ByteArray(0))
            } catch (_: IOException) {
                // The connection is gone; the relay reports it.
            }
        }.apply {
            isDaemon = true
            name = "npn-cli-stdin"
        }.start()
    }

    private const val STDIN_CHUNK = 64 * 1024
}

/** The app's side of one connection: [io] for the command, from the client's frames. */
internal class Connection(
    channel: SocketChannel,
) {
    val input = DataInputStream(Channels.newInputStream(channel).buffered())
    val out = DataOutputStream(Channels.newOutputStream(channel).buffered())

    fun io(cwd: Path): CliIo =
        CliIo(
            out = PrintStream(FrameOutputStream(out, Frame.OUT), true, Charsets.UTF_8),
            err = PrintStream(FrameOutputStream(out, Frame.ERR), true, Charsets.UTF_8),
            stdin = RemoteStdin(input, out),
            cwd = cwd,
        )

    fun exit(code: Int) {
        val bytes = java.io.ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.writeInt(code) }
        Frame.write(out, Frame.EXIT, bytes.toByteArray())
    }
}
