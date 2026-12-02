package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.util.NpnLog
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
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

    /** The app is open and has the library, and does not answer; or another command held it too long. */
    APP_RUNNING(9),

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
            )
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

internal fun outputFailed(
    failure: IOException,
    code: Int,
    io: CliIo,
): Int =
    if (failure.message?.contains(BROKEN_PIPE, ignoreCase = true) == true) {
        Exit.BROKEN_PIPE.code
    } else {
        io.err.println("Writing the output failed: ${failure.message}")
        if (code == Exit.OK.code) Exit.FAILED.code else code
    }

/** How the JDK words EPIPE. */
private const val BROKEN_PIPE = "Broken pipe"

/** This install as the command line names it: its version and the command that starts it. */
data class CliInstall(
    val version: String,
    /** The command that starts this install, as a user types it. */
    val invocation: String,
    /**
     * The command that starts this install again, word by word, for the app in the background
     * ([HeadlessHost]); null where a process started from a command cannot outlive it (the
     * Flatpak's sandbox ends with the command), so every command opens the library itself.
     */
    val relaunch: List<String>? = null,
) {
    companion object {
        /**
         * This install, from what each package leaves in the environment: the Flatpak's app id, the
         * AppImage's own path, jpackage's launcher (deb, rpm), or the jar `java -jar` runs.
         */
        fun detect(
            version: String,
            env: (String) -> String? = System::getenv,
            property: (String) -> String? = System::getProperty,
            java: () -> String? = {
                ProcessHandle
                    .current()
                    .info()
                    .command()
                    .orElse(null)
            },
        ): CliInstall {
            val jar =
                CliInstall::class.java.protectionDomain
                    ?.codeSource
                    ?.location
                    // The file's own path: a URL's path would spell a space %20.
                    ?.let { Path.of(it.toURI()).toString() }
                    ?.takeIf { it.endsWith(".jar") && property(LAUNCHER) == null }
            val flatpak = env("FLATPAK_ID")?.ifBlank { null }
            // The AppImage file, never the launcher inside its mount, which goes when this command ends.
            val program = env("APPIMAGE")?.ifBlank { null } ?: property(LAUNCHER)?.ifBlank { null }
            val invocation =
                flatpak?.let { "flatpak run ${shellQuoted(it)}" }
                    ?: program?.let(::shellQuoted)
                    ?: jar?.let { "java -jar ${shellQuoted(it)}" }
                    ?: PROGRAM
            val relaunch =
                when {
                    flatpak != null -> null
                    program != null -> listOf(program)
                    jar != null -> java()?.let { listOf(it, "-Duser.home=${property("user.home")}", "-jar", jar) }
                    else -> null
                }
            return CliInstall(version, invocation, relaunch)
        }

        /** [word] as a shell reads it back as one word: as it is where that is safe, else in single quotes. */
        internal fun shellQuoted(word: String): String =
            if (word.isNotEmpty() && word.all { it.isLetterOrDigit() || it in SAFE }) {
                word
            } else {
                "'" + word.replace("'", "'\\''") + "'"
            }

        /** The launcher jpackage started this app from, which jpackage names in this property. */
        private const val LAUNCHER = "jpackage.app-path"

        private const val SAFE = "_-./+=:,@%"
    }
}

/** Which process runs a command, on the library it has open. */
internal enum class Host {
    /** The app the user opened. */
    APP,

    /** The app, started by a command to run in the background without a window ([HeadlessHost]). */
    HEADLESS,

    /** The command's own process, which opens the library for that one command ([OwnHost]). */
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
