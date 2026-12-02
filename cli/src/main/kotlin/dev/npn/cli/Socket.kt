package dev.npn.cli

import dev.npn.core.util.NpnLog
import dev.npn.core.util.warn
import java.io.ByteArrayOutputStream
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
import java.util.concurrent.LinkedBlockingQueue

// How a command line reaches the running app: over a Unix domain socket in a folder only the user
// can open, in frames of [type][length][bytes]. The client sends its arguments and working folder;
// the app says when it starts the command (once the library is open), runs it on its own session and
// sends back stdout, stderr and the exit code, and asks for stdin only when a command reads it (an
// `import -`, ids on `-`), so a command that does not never waits on a terminal. A connection that
// ends before the command started is one the client may try again: nothing ran. A client that goes
// away (Ctrl-C) closes the socket, which stops its command in the app. The app that starts while
// it runs in the background sends a handover instead of a request, and the background host then
// quits once its commands are done.

/** Raised with every change to the frames below; a client and an app that disagree say so and stop. */
internal const val PROTOCOL = 2

internal object Frame {
    /** Client to app: the request (protocol, arguments, working folder). */
    const val REQUEST: Byte = 'Q'.code.toByte()

    /** Starting app to the background host, instead of a request: hand the library over. */
    const val HANDOVER: Byte = 'H'.code.toByte()

    /** Client to app: stdin bytes; an empty one is the end of stdin. */
    const val STDIN: Byte = 'I'.code.toByte()

    /** App to client: the command starts now; a connection that ends before this ran nothing. */
    const val ACCEPTED: Byte = 'A'.code.toByte()

    /** App to client: bytes for stdout. */
    const val OUT: Byte = 'O'.code.toByte()

    /** App to client: bytes for stderr. */
    const val ERR: Byte = 'E'.code.toByte()

    /** App to client: the command reads stdin; send it. */
    const val NEED_STDIN: Byte = 'N'.code.toByte()

    /** App to client: the command is done; four bytes of exit code follow. */
    const val EXIT: Byte = 'X'.code.toByte()

    /** The largest frame a reader takes. */
    const val MAX = 1 shl 24

    /** Bytes of a stream (stdout, stderr, stdin) go in frames of at most this many. */
    const val CHUNK = 1 shl 20

    /**
     * [length] bytes of [bytes] onto [out]: one frame, or for a stream's bytes as many frames of at
     * most [CHUNK] as they need, so any amount of output fits. Whole frames only, so two threads
     * writing never interleave their bytes.
     */
    fun write(
        out: DataOutputStream,
        type: Byte,
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size,
    ) = synchronized(out) {
        val streamed = type == OUT || type == ERR || type == STDIN
        if (!streamed && length > MAX) throw IOException("A frame of $length bytes")
        val step = if (streamed) CHUNK else MAX
        var at = offset
        do {
            val n = minOf(step, offset + length - at)
            out.writeByte(type.toInt())
            out.writeInt(n)
            out.write(bytes, at, n)
            at += n
        } while (at < offset + length)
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

/** What a client opens a connection with: a command to run, or a handover. */
internal sealed interface Opening {
    class Run(
        val request: Request,
    ) : Opening

    /** The app that starts asks the background host for the library ([Frame.HANDOVER]). */
    data object Handover : Opening
}

/** What a client asks: its arguments and the folder it runs in. */
internal class Request(
    val protocol: Int,
    val argv: List<String>,
    val cwd: String,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(protocol)
            out.writeInt(argv.size)
            argv.forEach { out.writeText(it) }
            out.writeText(cwd)
        }
        return bytes.toByteArray()
    }

    companion object {
        /**
         * A request; one of another [protocol] holds nothing else, as this build cannot read it.
         * Counts and lengths are checked against the bytes there are: a request that claims more
         * is refused, never allocated.
         */
        fun decode(bytes: ByteArray): Request {
            val input = DataInputStream(bytes.inputStream())
            val protocol = input.readInt()
            if (protocol != PROTOCOL) return Request(protocol, emptyList(), "")
            val count = input.readInt()
            // Each argument takes at least its four bytes of length.
            if (count < 0 ||
                count > input.available() / Int.SIZE_BYTES
            ) {
                throw IOException("A request of $count arguments")
            }
            val argv = List(count) { input.readText() }
            return Request(protocol, argv, input.readText())
        }

        private fun DataOutputStream.writeText(text: String) {
            val bytes = text.encodeToByteArray()
            writeInt(bytes.size)
            write(bytes)
        }

        private fun DataInputStream.readText(): String {
            val length = readInt()
            if (length < 0 || length > available()) throw IOException("A text of $length bytes")
            return ByteArray(length).also { readFully(it) }.decodeToString()
        }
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
 * The client half: hands [argv] to the app listening at [socket] and relays its answer onto [io].
 * Returns the command's exit code, or null when no app took the command: none listens there, or the
 * one there closed the connection before it started the command (it was handing the library over,
 * or had more clients than it serves). The caller then asks again, or runs the command itself.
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
            val relay = Relay(input, out, io)
            try {
                Frame.write(out, Frame.REQUEST, Request(PROTOCOL, argv, io.cwd.toString()).encode())
                relay.run()
            } catch (e: IOException) {
                if (!relay.started) {
                    // Nothing ran: the app closed this connection before it took the command.
                    null
                } else {
                    log.warn("Command line: the app's connection broke", e)
                    io.err.println("The connection to the app broke before the command finished: ${e.message}")
                    Exit.FAILED.code
                }
            }
        }
    }

    /** The app's frames onto [io], until the command's exit code. */
    private class Relay(
        private val input: DataInputStream,
        private val out: DataOutputStream,
        private val io: CliIo,
    ) {
        /** Whether the app said it started the command, or answered it already. */
        var started = false
            private set

        fun run(): Int {
            while (true) {
                val (type, bytes) =
                    try {
                        Frame.read(input)
                    } catch (e: EOFException) {
                        if (!started) throw e
                        io.err.println("The app closed the connection before the command finished.")
                        return Exit.FAILED.code
                    }
                when (type) {
                    Frame.ACCEPTED -> {
                        started = true
                    }

                    Frame.OUT -> {
                        io.out.write(bytes)
                        // Nobody reads what is left (`| head` ended): closing the connection stops
                        // the command in the app.
                        io.outFailure()?.let { return outputFailed(it, Exit.OK.code, io) }
                    }

                    Frame.ERR -> {
                        io.err.write(bytes)
                    }

                    Frame.NEED_STDIN -> {
                        sendStdin(io.stdin, out)
                    }

                    Frame.EXIT -> {
                        started = true
                        val code = DataInputStream(bytes.inputStream()).readInt()
                        return withOutputChecked(code, io)
                    }

                    else -> {
                        throw IOException("An unknown frame from the app")
                    }
                }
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

    /**
     * Ask the background host listening at [socket] to hand the library over: it takes no more
     * commands, and quits once those it runs are done. False when nothing listens there.
     */
    fun handover(socket: Path): Boolean =
        try {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.connect(UnixDomainSocketAddress.of(socket))
                Frame.write(DataOutputStream(Channels.newOutputStream(channel)), Frame.HANDOVER, ByteArray(0))
                true
            }
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }

    private const val STDIN_CHUNK = 64 * 1024
}

/**
 * The app's side of one connection. After the request, [listen] reads every frame the client sends:
 * its stdin, which [io]'s stdin hands the command, and the end of the connection, which a client
 * that went away leaves.
 */
internal class Connection(
    channel: SocketChannel,
) {
    val input = DataInputStream(Channels.newInputStream(channel).buffered())
    val out = DataOutputStream(Channels.newOutputStream(channel).buffered())

    // Bounded: a client sends stdin faster than a command reads it (a large `import -` into a busy
    // app), and what waits here is the app's memory. A full queue stops [listen] reading, so the
    // client's writes wait instead.
    private val stdin = LinkedBlockingQueue<ByteArray>(STDIN_FRAMES)

    /** The client's first frame: its request, or a handover. */
    fun opening(): Opening {
        val (type, bytes) = Frame.read(input)
        return when (type) {
            Frame.REQUEST -> Opening.Run(Request.decode(bytes))
            Frame.HANDOVER -> Opening.Handover
            else -> throw IOException("The client sent no request")
        }
    }

    /**
     * Read the client's frames until it closes the connection, which this returns on. A client
     * only ever sends stdin after its request; anything else ends the connection too.
     */
    fun listen() {
        try {
            while (true) {
                val (type, bytes) = Frame.read(input)
                if (type != Frame.STDIN) break
                stdin.put(bytes)
            }
        } catch (_: IOException) {
            // The client went away.
        } finally {
            // What it sent and the command has not read is nobody's now; the marker needs the room.
            stdin.clear()
            stdin.put(GONE)
        }
    }

    /** Tell the client its command starts now. */
    fun accept() = Frame.write(out, Frame.ACCEPTED, ByteArray(0))

    fun io(cwd: Path): CliIo =
        CliIo(
            out = PrintStream(FrameOutputStream(out, Frame.OUT), true, Charsets.UTF_8),
            err = PrintStream(FrameOutputStream(out, Frame.ERR), true, Charsets.UTF_8),
            stdin = RemoteStdin(),
            cwd = cwd,
        )

    fun exit(code: Int) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.writeInt(code) }
        Frame.write(out, Frame.EXIT, bytes.toByteArray())
    }

    /**
     * The client's stdin, as the command reads it: nothing is asked of the client until a command
     * first reads, then its stdin arrives through [listen] until an empty frame ends it.
     */
    private inner class RemoteStdin : InputStream() {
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
                val next = stdin.take()
                if (next === GONE) {
                    stdin.put(GONE)
                    throw IOException("The client went away")
                }
                if (next.isEmpty()) ended = true
                chunk = next
                at = 0
            }
            val n = minOf(len, chunk.size - at)
            System.arraycopy(chunk, at, b, off, n)
            at += n
            return n
        }
    }

    private companion object {
        const val BYTE_MASK = 0xFF

        /** Stdin frames waiting for the command: at most this many client reads' worth. */
        const val STDIN_FRAMES = 16

        /** Put on the stdin queue when the client is gone; compared by identity. */
        val GONE = ByteArray(0)
    }
}
