package dev.npn.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.UsageError
import dev.npn.core.index.MetadataWriteBlocked
import dev.npn.core.util.NpnJson
import dev.npn.core.util.error
import dev.npn.core.util.reason
import dev.npn.core.util.runCatchingCancellable

/**
 * Runs one command line: parses it against the command tree, runs the command, and turns whatever
 * ends it into what the caller sees, a message on stderr and an exit code. The app and the command
 * line's own process both run commands through here, so a command behaves the same in either.
 */
internal object CliHost {
    suspend fun execute(
        argv: List<String>,
        context: CliContext,
    ): Int {
        val root = commandTree(context)
        val failure = runCatchingCancellable { root.parse(argv) }.exceptionOrNull() ?: return Exit.OK.code
        val json = wantsJson(argv)
        return when (failure) {
            is CliFailure -> {
                fail(context, json, failure.exit, failure.reason())
            }

            is UsageError -> {
                if (json) {
                    fail(context, true, Exit.USAGE, root.getFormattedHelp(failure)?.trim() ?: failure.reason())
                } else {
                    root.echoFormattedHelp(failure)
                    Exit.USAGE.code
                }
            }

            is CliktError -> {
                // Help, or a message a command asked to print: text whatever the flags.
                root.echoFormattedHelp(failure)
                failure.statusCode
            }

            is MetadataWriteBlocked -> {
                fail(context, json, Exit.WRITE_BLOCKED, "The library refuses changes now: ${failure.block.wire}.")
            }

            is IllegalArgumentException -> {
                // A facet's refusal of a value or a name it was given.
                fail(context, json, Exit.FAILED, failure.reason())
            }

            else -> {
                context.log.error("Command line: a command failed", failure)
                fail(context, json, Exit.FAILED, failure.reason())
            }
        }
    }

    /** Whether [argv] asks for JSON: an option, not an argument that happens to read so after "--". */
    fun wantsJson(argv: List<String>): Boolean = "--json" in options(argv)

    /**
     * Whether [argv] runs a command that opens the library: not help, the version or the skill,
     * which never start the app in the background.
     */
    fun readsLibrary(argv: List<String>): Boolean {
        if (options(argv).any { it == "--help" || it == "-h" }) return false
        var command: CoreSuspendingCliktCommand = commandTree()
        // Down the words that name commands: `tag` alone names none that runs, `tag add` does.
        for (word in argv) {
            command = command.registeredSubcommands().firstOrNull { it.commandName == word } ?: break
        }
        return command is NpnCommand && (command !is LocalCommand || command.readsLibrary)
    }

    private fun options(argv: List<String>) = argv.takeWhile { it != "--" }

    private fun fail(
        context: CliContext,
        json: Boolean,
        exit: Exit,
        message: String,
    ): Int = fail(context.io, json, exit, message)

    /** [message] on [io]'s stderr, as JSON where [json], else [terminalSafe], and [exit]'s code. */
    fun fail(
        io: CliIo,
        json: Boolean,
        exit: Exit,
        message: String,
    ): Int {
        val text =
            if (json) {
                NpnJson.Persisted.encodeToString(
                    ErrorJson.serializer(),
                    ErrorJson(error = ErrorBody(exit.wire, message)),
                )
            } else {
                // A message may name what the library holds: a saved view's name, a field's key.
                terminalSafe(message)
            }
        io.err.println(text)
        return exit.code
    }
}
