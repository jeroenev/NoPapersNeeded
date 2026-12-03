package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.CliInstall
import dev.npn.core.util.NpnLog
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/** How a command ended, as the process's exit code. The numbers are part of the interface. */
enum class Exit(
    val code: Int,
) {
    OK(0),
    FAILED(1),
    USAGE(2),

    /** Command-line access is off in the app's settings. */
    DISABLED(3),

    /** The command changes the library, and the settings allow reading only. */
    NEEDS_WRITE(4),

    /** No library is set up, or it does not open. */
    NO_LIBRARY(5),

    /** No document has the id given, or several start with it. */
    NO_DOCUMENT(6),

    /** Some of the items given failed; the others were done. */
    PARTIAL(7),

    /** The library refuses writes now (the session's write block). */
    WRITE_BLOCKED(8),

    /** The app is open and has the library, and its command line is off: the user turns it on, or closes the app. */
    APP_RUNNING(9),

    /**
     * The library is busy for now: the app is still opening it (a first open reads every file), or
     * took no command in time. Run the command again in a while.
     */
    BUSY(10),

    /**
     * The command would change more documents than it changes without `--yes`, and was not given it:
     * nothing was changed. Look with `--dry-run`, and pass `--yes` once the change is meant.
     */
    NEEDS_YES(11),

    /**
     * Stdout was closed before the output was written (its reader, such as `head`, ended): what a
     * process that SIGPIPE ends exits with, and as silently.
     */
    BROKEN_PIPE(141),
}

/** A command's expected failure: [message] goes to stderr and [exit] is the exit code. */
internal class CliFailure(
    val exit: Exit,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Where a command reads and writes: the terminal's streams, or a client's across the socket. */
class CliIo(
    val out: PrintStream,
    val err: PrintStream,
    val stdin: InputStream,
    /** The caller's working directory, which a relative path argument is resolved against. */
    val cwd: Path,
    /** The first write to stdout that failed, which [out], a [PrintStream], keeps to itself; null while none has. */
    internal val outFailure: () -> IOException? = { null },
    /** Whether stdout is a pipe or a socket, where a failed write means its reader is gone. */
    internal val outIsPipe: Boolean = false,
) {
    companion object {
        /** This process's own streams and working directory. */
        fun system(): CliIo {
            val stdout = WatchedOutput(FileOutputStream(FileDescriptor.out))
            return CliIo(
                out = PrintStream(stdout.buffered(), false, Charsets.UTF_8),
                err = PrintStream(FileOutputStream(FileDescriptor.err), true, Charsets.UTF_8),
                stdin = System.`in`,
                cwd = Path.of("").toAbsolutePath(),
                outFailure = stdout::failure,
                outIsPipe = isPipe(Path.of("/proc/self/fd/1")),
            )
        }

        /**
         * Whether the descriptor at [fd] (a `/proc/self/fd` link) is a pipe or a socket: what Linux
         * names `pipe:[…]` and `socket:[…]` there. False where there is no such link to read.
         */
        internal fun isPipe(fd: Path): Boolean =
            try {
                Files.readSymbolicLink(fd).toString().let { it.startsWith("pipe:") || it.startsWith("socket:") }
            } catch (_: IOException) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            }
    }
}

/** [out], remembering the first write that failed: a full disk, or a pipe whose reader ended. */
internal class WatchedOutput(
    out: OutputStream,
) : FilterOutputStream(out) {
    @Volatile
    private var failed: IOException? = null

    fun failure(): IOException? = failed

    override fun write(b: Int) = watched { out.write(b) }

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) = watched { out.write(b, off, len) }

    override fun flush() = watched { out.flush() }

    private inline fun watched(write: () -> Unit) {
        try {
            write()
        } catch (e: IOException) {
            if (failed == null) failed = e
            throw e
        }
    }
}

/**
 * [code], unless stdout failed: a pipe whose reader ended is [Exit.BROKEN_PIPE], without a word,
 * as for a process SIGPIPE ends; any other failure (a full disk) is said, and fails the command.
 */
internal fun withOutputChecked(
    code: Int,
    io: CliIo,
): Int {
    io.out.flush()
    return io.outFailure()?.let { outputFailed(it, code, io) } ?: code
}

/**
 * A pipe that fails a write has lost its reader: nothing else fails a write to one (a full disk
 * never does). The message is the system's, in the user's language, so it decides only where
 * stdout is not known to be a pipe, and only in English.
 */
internal fun outputFailed(
    failure: IOException,
    code: Int,
    io: CliIo,
): Int =
    if (io.outIsPipe || failure.message?.contains(BROKEN_PIPE, ignoreCase = true) == true) {
        Exit.BROKEN_PIPE.code
    } else {
        io.err.println("Writing the output failed: ${failure.message}")
        if (code == Exit.OK.code) Exit.FAILED.code else code
    }

/** How the C library words EPIPE in English. */
private const val BROKEN_PIPE = "Broken pipe"

/** Where in the app the command line's access is turned on, as its messages name it. */
internal const val ACCESS_SETTING = "Settings > Security > Command line"

/** Which process runs a command, on the library it has open. */
internal enum class Host {
    /** The app the user opened. */
    APP,

    /** The app, started by a command to run in the background without a window ([HeadlessHost]). */
    HEADLESS,

    /** The command's own process, which runs a command that needs no library, and never opens one. */
    COMMAND,
}

/** Everything one invocation's commands share. */
internal class CliContext(
    val io: CliIo,
    val mode: CliAccess,
    val install: CliInstall,
    val gate: LibraryGate,
    val log: NpnLog,
    val host: Host,
)
