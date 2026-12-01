package dev.npn.cli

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
        val json = "--json" in argv
        return when (failure) {
            is CliFailure -> {
                fail(context, json, failure.exit, failure.reason())
            }

            is CliktError -> {
                // Help, a usage error with its hint, or a message a command asked to print.
                root.echoFormattedHelp(failure)
                if (failure is UsageError) Exit.USAGE.code else failure.statusCode
            }

            is MetadataWriteBlocked -> {
                fail(context, json, Exit.WRITE_BLOCKED, "The library refuses changes now: ${failure.block.name}.")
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

    private fun fail(
        context: CliContext,
        json: Boolean,
        exit: Exit,
        message: String,
    ): Int {
        val text =
            if (json) {
                NpnJson.Persisted.encodeToString(ErrorJson.serializer(), ErrorJson(ErrorBody(exit.name, message)))
            } else {
                message
            }
        context.io.err.println(text)
        return exit.code
    }
}
