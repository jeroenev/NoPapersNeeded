package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.util.NpnLog
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStream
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

    /** The library refuses writes now (`LibrarySession.writeBlock`). */
    WRITE_BLOCKED(8),

    /** The app is open and has the library; a command runs only while it is closed. */
    APP_RUNNING(9),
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
) {
    companion object {
        /** This process's own streams and working directory. */
        fun system(): CliIo =
            CliIo(
                out = PrintStream(FileOutputStream(FileDescriptor.out).buffered(), false, Charsets.UTF_8),
                err = PrintStream(FileOutputStream(FileDescriptor.err), true, Charsets.UTF_8),
                stdin = System.`in`,
                cwd = Path.of("").toAbsolutePath(),
            )
    }
}

/** This install as the command line names it: its version and the command that starts it. */
data class CliInstall(
    val version: String,
    val invocation: String,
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
        ): CliInstall {
            val jar =
                CliInstall::class.java.protectionDomain
                    ?.codeSource
                    ?.location
                    ?.path
                    ?.takeIf { it.endsWith(".jar") && property(LAUNCHER) == null }
            val invocation =
                env("FLATPAK_ID")?.ifBlank { null }?.let { "flatpak run $it" }
                    ?: env("APPIMAGE")?.ifBlank { null }
                    ?: property(LAUNCHER)?.ifBlank { null }
                    ?: jar?.let { "java -jar $it" }
                    ?: PROGRAM
            return CliInstall(version, invocation)
        }

        /** The launcher jpackage started this app from, which jpackage names in this property. */
        private const val LAUNCHER = "jpackage.app-path"
    }
}

/** Everything one invocation's commands share. */
internal class CliContext(
    val io: CliIo,
    val mode: CliAccess,
    val install: CliInstall,
    val gate: LibraryGate,
    val log: NpnLog,
    /** Whether the command runs in the open app, rather than in a process of its own. */
    val inApp: Boolean,
)
