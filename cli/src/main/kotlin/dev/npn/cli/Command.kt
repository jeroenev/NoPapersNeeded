package dev.npn.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.npn.core.util.NpnJson
import dev.npn.core.util.info
import kotlinx.serialization.SerializationStrategy
import java.io.PrintStream

/** A command line a command's help and the skill show as an example, without the program's name. */
internal data class Example(
    val args: String,
    val what: String,
)

/**
 * One command. Its [summary] and [examples] are what `--help` and the skill print, read from here
 * and nowhere else; `SkillTest` parses every example with the real parser.
 */
internal abstract class NpnCommand(
    name: String,
    val summary: String,
    val examples: List<Example> = emptyList(),
) : CoreSuspendingCliktCommand(name) {
    protected val cli: CliContext by requireObject()
    protected val json by option("--json", help = "Print JSON instead of text.").flag()

    override fun help(context: Context): String = summary

    /** Print [value]: as JSON with `--json`, else as [text] writes it. */
    protected fun <T> emit(
        serializer: SerializationStrategy<T>,
        value: T,
        text: PrintStream.(T) -> Unit,
    ) {
        if (json) cli.io.out.println(NpnJson.Persisted.encodeToString(serializer, value)) else cli.io.out.text(value)
    }
}

/** A command that needs no library, or reads it only when access is on: works while access is off. */
@Suppress("AbstractClassCanBeConcreteClass") // A kind of command: each subclass implements Clikt's run().
internal abstract class LocalCommand(
    name: String,
    summary: String,
    examples: List<Example> = emptyList(),
) : NpnCommand(name, summary, examples)

/** A command that reads the library. It is handed a [LibraryReads], which has nothing to write with. */
internal abstract class ReadCommand(
    name: String,
    summary: String,
    examples: List<Example> = emptyList(),
) : NpnCommand(name, summary, examples) {
    final override suspend fun run() = cli.gate.reading { read(it) }

    protected abstract suspend fun read(library: LibraryReads)
}

/**
 * A command that changes the library, in two steps. [plan] works out what to do from a
 * [LibraryReads] (which documents, which values, validated), and only [apply] gets a
 * [LibraryWrites]. `--dry-run` runs [plan] and prints its [preview], so a dry run has nothing to
 * write with either.
 */
internal abstract class WriteCommand<P>(
    name: String,
    summary: String,
    examples: List<Example> = emptyList(),
) : NpnCommand(name, summary, examples) {
    private val dryRun by option("--dry-run", help = "Print what would change, and change nothing.").flag()
    private val yes by option("--yes", help = "Go ahead with a change to more than $BULK_LIMIT documents.").flag()

    final override suspend fun run() =
        cli.gate.writing { library ->
            val plan = plan(library)
            if (dryRun) {
                report(preview(plan))
            } else {
                val size = size(plan)
                if (size > BULK_LIMIT && !yes) {
                    throw CliFailure(
                        Exit.USAGE,
                        "This changes $size documents; pass --yes to go ahead, or --dry-run to look.",
                    )
                }
                val results = apply(library, plan)
                // The command and how much it touched; never a name, a tag or a path.
                cli.log.info("Command line: $commandName on $size item(s), ${results.count { it.failed }} failed")
                report(results)
            }
        }

    protected abstract suspend fun plan(library: LibraryReads): P

    /** What [apply] would do with [plan], one result per item. */
    protected abstract fun preview(plan: P): List<ResultJson>

    protected abstract suspend fun apply(
        library: LibraryWrites,
        plan: P,
    ): List<ResultJson>

    /** How many documents [plan] changes, for the bulk limit. */
    protected abstract fun size(plan: P): Int

    private fun report(results: List<ResultJson>) {
        emit(ResultsJson.serializer(), ResultsJson(dryRun = dryRun, results = results)) { all ->
            all.results.forEach { result ->
                val item = if (result.item.length == FULL_ID_LENGTH) result.item.take(SHORT_ID) else result.item
                println(listOfNotNull(item, result.outcome, result.detail).joinToString("  "))
            }
        }
        val failed = results.count { it.failed }
        when {
            failed == 0 -> Unit
            failed == results.size -> throw CliFailure(Exit.FAILED, "Nothing was done: $failed failed.")
            else -> throw CliFailure(Exit.PARTIAL, "$failed of ${results.size} failed.")
        }
    }

    private companion object {
        /** A write over more documents than this needs `--yes`. */
        const val BULK_LIMIT = 25
        const val FULL_ID_LENGTH = 64
    }
}

/** A command that only groups others, as `tag` groups `tag add` and `tag remove`. */
internal class GroupCommand(
    name: String,
    private val summary: String,
) : CoreSuspendingCliktCommand(name) {
    override fun help(context: Context): String = summary

    override suspend fun run() = Unit
}
