package dev.npn.cli

import dev.npn.core.util.NpnLog
import dev.npn.core.util.warn
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// How a command line reaches the running app: over a Unix domain socket in a folder only the user
// can open, in frames of [type][length][bytes]. The client sends its arguments and working folder;
// the app says when it starts the command (once the library is open), runs it on its own session and
// sends back stdout, stderr and the exit code, and asks for stdin only when a command reads it (an
// `import -`, ids on `-`), so a command that does not never waits on a terminal. A connection that
// ends before the command started is one the client may try again: nothing ran. A client that goes
// away (Ctrl-C) closes the socket, which stops its command in the app. The app that starts while
// another process has the library sends a handover instead of a request: the host answers which it
// is, and the app in the background then quits once its commands are done. Whoever has the library
// listens from the moment it has it until it lets go, so the socket is what says who has it.

/**
 * Raised with every change to the frames below; an app and a client that disagree say so and stop,
 * and the app in the background quits, for the client to start this build's.
 */
internal const val PROTOCOL = 3

internal object Frame {
    /** Client to app: the request (protocol, arguments, working folder). */
    const val REQUEST: Byte = 'Q'.code.toByte()

    /**
     * Starting app to whoever has the library, instead of a request: say which you are, and hand the
     * library over if you are the app in the background ([HOLDER] answers).
     */
    const val HANDOVER: Byte = 'H'.code.toByte()

    /** Host to the starting app: one byte, [Holder.APP]'s or [Holder.HEADLESS]'s ([Holder.wire]). */
    const val HOLDER: Byte = 'W'.code.toByte()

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

    /** Bytes of stdout and stderr go in frames of at most this many. */
    const val CHUNK = 1 shl 20

    /**
     * Bytes of stdin go in frames of at most this many, and the app takes no larger one: what waits
     * for a command that reads slower than its client sends is the app's memory.
     */
    const val STDIN_CHUNK = 1 shl 16

    /** One frame of [type] holding [bytes]. Whole frames only, so two threads writing never interleave. */
    fun write(
        out: DataOutputStream,
        type: Byte,
        bytes: ByteArray,
    ) = synchronized(out) {
        if (bytes.size > MAX) throw IOException("A frame of ${bytes.size} bytes")
        out.writeByte(type.toInt())
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    /**
     * [length] bytes of a stream ([OUT], [ERR], [STDIN]) from [bytes], in as many frames of [type]
     * as they need, so any amount fits.
     */
    fun writeStream(
        out: DataOutputStream,
        type: Byte,
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size,
    ) = synchronized(out) {
        val step = if (type == STDIN) STDIN_CHUNK else CHUNK
        var at = offset
        while (at < offset + length) {
            val n = minOf(step, offset + length - at)
            out.writeByte(type.toInt())
            out.writeInt(n)
            out.write(bytes, at, n)
            at += n
        }
        out.flush()
    }

    /** The next frame from [input]: its type and its bytes, refused when it is larger than [limit]. */
    fun read(
        input: DataInputStream,
        limit: Int = MAX,
    ): Pair<Byte, ByteArray> {
        val type = input.readByte()
        val length = input.readInt()
        if (length !in 0..limit) throw IOException("A frame of $length bytes")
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
        if (len > 0) Frame.writeStream(out, type, b, off, len)
    }
}

/** What a client got of the app it asked. */
internal sealed interface Answer {
    /** The app ran the command; its exit code. */
    data class Ran(
        val code: Int,
    ) : Answer

    /** Nothing listens on the socket. */
    data object NoHost : Answer

    /**
     * An app took the connection and closed it before it started the command: it was handing the
     * library over, or ran as many commands as it runs at once. Nothing ran; ask again.
     */
    data object Later : Answer
}

/**
 * The client half: hands [argv] to the app listening at [socket] and relays its answer onto [io].
 * [ask] says whether an app ran the command, none listens, or the one there would not take it now;
 * [run] is the exit code, or null when no app ran it.
 */
internal object CliClient {
    fun run(
        socket: Path,
        argv: List<String>,
        io: CliIo,
        log: NpnLog,
    ): Int? = (ask(socket, argv, io, log) as? Answer.Ran)?.code

    /**
     * [onConnected] runs once a host took the connection, before anything else: a host listens only
     * while it has the library.
     */
    fun ask(
        socket: Path,
        argv: List<String>,
        io: CliIo,
        log: NpnLog,
        onConnected: () -> Unit = {},
    ): Answer {
        val channel = connect(socket) ?: return Answer.NoHost
        onConnected()
        return channel.use {
            val input = DataInputStream(ChannelInput(channel).buffered())
            val out = DataOutputStream(ChannelOutput(channel).buffered())
            val relay = Relay(input, out, io)
            try {
                Frame.write(out, Frame.REQUEST, Request(PROTOCOL, argv, io.cwd.toString()).encode())
                Answer.Ran(relay.run())
            } catch (e: IOException) {
                if (!relay.started) {
                    // Nothing ran: the app closed this connection before it took the command.
                    Answer.Later
                } else {
                    log.warn("Command line: the app's connection broke", e)
                    io.err.println("The connection to the app broke before the command finished: ${e.message}")
                    Answer.Ran(Exit.FAILED.code)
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
                val buffer = ByteArray(Frame.STDIN_CHUNK)
                while (true) {
                    val n = stdin.read(buffer)
                    if (n < 0) break
                    if (n > 0) Frame.writeStream(out, Frame.STDIN, buffer, 0, n)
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

    /** A connection to the host at [socket]; null where none listens (no socket, or one a host that ended left). */
    private fun connect(socket: Path): SocketChannel? {
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        return try {
            channel.connect(UnixDomainSocketAddress.of(socket))
            channel
        } catch (_: IOException) {
            channel.close()
            null
        } catch (_: UnsupportedOperationException) {
            channel.close()
            null
        }
    }

    /**
     * Ask whoever listens at [socket] which it is, and the app in the background to hand the library
     * over: it takes no more commands, and quits once those it runs are done. It answers at once;
     * one that does not within [wait] is [Holder.SILENT].
     */
    fun handover(
        socket: Path,
        wait: Duration = HOLDER_WAIT,
    ): Holder {
        val channel =
            try {
                connect(socket)
            } catch (_: IOException) {
                null
            } ?: return Holder.NONE
        return channel.use {
            val answer = AtomicReference(Holder.SILENT)
            try {
                Frame.write(DataOutputStream(ChannelOutput(channel)), Frame.HANDOVER, ByteArray(0))
                // Read on a thread of its own: a blocked read of a channel has no timeout, and closing
                // the channel is what ends it.
                val reader =
                    Thread({
                        try {
                            val (type, bytes) = Frame.read(DataInputStream(ChannelInput(channel)), 1)
                            if (type == Frame.HOLDER && bytes.size == 1) Holder.of(bytes[0])?.let(answer::set)
                        } catch (_: IOException) {
                            // Closed without an answer: an older build, or one ending.
                        }
                    }, "npn-cli-holder")
                reader.isDaemon = true
                reader.start()
                reader.join(wait.inWholeMilliseconds)
            } catch (_: IOException) {
                // Gone before it was asked.
            }
            answer.get()
        }
    }

    /** How long the starting app waits for a host's answer to a handover. */
    private val HOLDER_WAIT = 2.seconds
}

/** Who answered a handover ([CliClient.handover]). */
enum class Holder(
    internal val wire: Byte,
) {
    /** The app the user opened: it keeps the library. */
    APP('A'.code.toByte()),

    /** The app in the background: it hands the library over. */
    HEADLESS('H'.code.toByte()),

    /** Something took the connection and said nothing: an older build, or a host that is ending. */
    SILENT(0),

    /** Nothing listens. */
    NONE(0),
    ;

    internal companion object {
        fun of(wire: Byte): Holder? = listOf(APP, HEADLESS).firstOrNull { it.wire == wire }
    }
}

/**
 * [channel]'s bytes as a stream. Not `Channels.newInputStream`: before Java 19, its streams of one
 * channel share one lock, so a read waiting for the peer blocks every write (JDK-8279339), and a host
 * whose listener waits for stdin could never send the output. A channel's own reads and writes keep
 * apart.
 */
internal class ChannelInput(
    private val channel: SocketChannel,
) : InputStream() {
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE_MASK
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int = if (len == 0) 0 else channel.read(ByteBuffer.wrap(b, off, len))

    private companion object {
        const val BYTE_MASK = 0xFF
    }
}

/**
 * Bytes onto [channel], as [ChannelInput] reads them. It knows since when a write has waited for the
 * peer to read ([stalledNanos]): a client that stopped reading its output.
 */
internal class ChannelOutput(
    private val channel: SocketChannel,
) : OutputStream() {
    @Volatile
    private var writingSince = 0L

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        val buffer = ByteBuffer.wrap(b, off, len)
        writingSince = System.nanoTime()
        try {
            while (buffer.hasRemaining()) channel.write(buffer)
        } finally {
            writingSince = 0L
        }
    }

    /** How long the write under way has waited, in nanoseconds; 0 when none is under way. */
    fun stalledNanos(): Long = writingSince.let { if (it == 0L) 0L else System.nanoTime() - it }
}

/**
 * The app's side of one connection. After the request, [listen] reads every frame the client sends:
 * its stdin, which [io]'s stdin hands the command, and the end of the connection, which a client
 * that went away leaves.
 */
internal class Connection(
    private val channel: SocketChannel,
    /** Whether the host handed the library over: a command then waits for its client only so long. */
    private val handedOver: () -> Boolean = { false },
) {
    val input = DataInputStream(ChannelInput(channel).buffered())
    private val sink = ChannelOutput(channel)
    val out = DataOutputStream(sink.buffered())

    // Bounded: a client sends stdin faster than a command reads it (a large `import -` into a busy
    // app), and what waits here is the app's memory. A full queue stops [listen] reading, so the
    // client's writes wait instead.
    private val stdin = LinkedBlockingQueue<ByteArray>(STDIN_FRAMES)

    /** Set once the client is gone; what it sent and the command has not read is nobody's then. */
    @Volatile
    private var closed = false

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
     * only ever sends stdin after its request; anything else ends the connection too. Interrupted
     * (the command's listener stopped), it ends as if the client had gone.
     */
    fun listen() {
        try {
            while (true) {
                val (type, bytes) = Frame.read(input, Frame.STDIN_CHUNK)
                if (type != Frame.STDIN) break
                stdin.put(bytes)
            }
        } catch (_: IOException) {
            // The client went away.
        } catch (_: InterruptedException) {
            // Stopped while the command had not taken what the client sent.
        } finally {
            // Nothing here blocks: an interrupted thread could not wait to hand on a marker.
            closed = true
            stdin.clear()
        }
    }

    /** Tell the client its command starts now. */
    fun accept() = Frame.write(out, Frame.ACCEPTED, ByteArray(0))

    /** Tell the starting app which host this is ([Frame.HOLDER]). */
    fun holder(holder: Holder) = Frame.write(out, Frame.HOLDER, byteArrayOf(holder.wire))

    /**
     * Whether, once the host handed the library over, the client has kept the command waiting too
     * long: it reads none of the output (a pager left open). Its stdin is [RemoteStdin]'s to time.
     */
    fun stalledAfterHandover(): Boolean =
        handedOver() && sink.stalledNanos() >= TimeUnit.MILLISECONDS.toNanos(HANDOVER_CLIENT_WAIT_MILLIS)

    /** End the connection: a write or read waiting on it fails, and the client sees it closed. */
    fun abort() {
        try {
            channel.close()
        } catch (_: IOException) {
            // Closed already.
        }
    }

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
     * first reads, then its stdin arrives through [listen] until an empty frame ends it. Once the
     * host has handed the library over, a command that gets nothing for [HANDOVER_CLIENT_WAIT_MILLIS] fails,
     * so a client that never sends (stdin left at a terminal) does not keep the app waiting.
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
                val next = next()
                if (next.isEmpty()) ended = true
                chunk = next
                at = 0
            }
            val n = minOf(len, chunk.size - at)
            System.arraycopy(chunk, at, b, off, n)
            at += n
            return n
        }

        private fun next(): ByteArray {
            var waitedSinceHandover = 0L
            while (true) {
                val next =
                    try {
                        stdin.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException(e.message)
                    }
                if (next != null) return next
                if (handedOver()) waitedSinceHandover += POLL_MILLIS
                ended(waitedSinceHandover)?.let { throw IOException(it) }
            }
        }

        /** Why no more stdin comes, or null while it may. */
        private fun ended(waitedSinceHandover: Long): String? =
            when {
                closed -> {
                    "The client went away"
                }

                waitedSinceHandover >= HANDOVER_CLIENT_WAIT_MILLIS -> {
                    "The app was opened while this command waited for its input. Run the command again."
                }

                else -> {
                    null
                }
            }
    }

    private companion object {
        const val BYTE_MASK = 0xFF

        /** Stdin frames waiting for the command: at most this many client reads' worth. */
        const val STDIN_FRAMES = 16

        const val POLL_MILLIS = 100L

        /**
         * How long, once the library is handed over, a command waits for its client: for more of its
         * stdin, or to read its output.
         */
        const val HANDOVER_CLIENT_WAIT_MILLIS = 10_000L
    }
}
