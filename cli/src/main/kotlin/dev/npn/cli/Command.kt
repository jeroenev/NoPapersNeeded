package dev.npn.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.npn.core.app.DocListItem
import dev.npn.core.index.MetadataWriteBlocked
import dev.npn.core.util.NpnJson
import dev.npn.core.util.info
import dev.npn.core.util.reason
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.warn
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

    /** One result per item, as every command that acts on items prints them: a line each, or [ResultsJson]. */
    protected fun printResults(
        results: List<ResultJson>,
        dryRun: Boolean,
    ) = emit(ResultsJson.serializer(), ResultsJson(dryRun = dryRun, results = results)) { all ->
        all.results.forEach { result ->
            val item = if (result.item.length == FULL_ID_LENGTH) result.item.take(SHORT_ID) else result.item
            println(listOfNotNull(item, result.outcome, result.detail).joinToString("  "))
        }
    }

    /** What [results] make the exit code: [Exit.PARTIAL] when some failed, [Exit.FAILED] when all did. */
    protected fun failureOf(results: List<ResultJson>): CliFailure? {
        val failed = results.count { it.failed }
        return when {
            failed == 0 -> null
            failed < results.size -> CliFailure(Exit.PARTIAL, "$failed of ${results.size} failed.")
            else -> CliFailure(Exit.FAILED, "Nothing was done: $failed failed.")
        }
    }

    private companion object {
        const val FULL_ID_LENGTH = 64
    }
}

/** A command that needs no library, or reads it only when access is on: works while access is off. */
@Suppress("AbstractClassCanBeConcreteClass") // A kind of command: each subclass implements Clikt's run().
internal abstract class LocalCommand(
    name: String,
    summary: String,
    examples: List<Example> = emptyList(),
) : NpnCommand(name, summary, examples) {
    /** Whether it reads the library when access is on, so it is run where the library is open. */
    open val readsLibrary: Boolean = false
}

/** A command that reads the library. It is handed a [LibraryReads], which has nothing to write with. */
internal abstract class ReadCommand(
    name: String,
    summary: String,
    examples: List<Example> = emptyList(),
) : NpnCommand(name, summary, examples) {
    final override suspend fun run() = cli.gate.reading { read(it) }

    protected abstract suspend fun read(library: LibraryReads)
}

/** What one item of a command is called in its result: [item] as given, and the document it is, where known. */
internal class Subject(
    val item: String,
    val id: String? = null,
) {
    fun result(
        outcome: String,
        detail: String? = null,
    ) = ResultJson(item, outcome, detail, id)
}

/** A document as the subject of a result: named by its id. */
internal val DocListItem.subject: Subject get() = Subject(doc.docId, doc.docId)

internal fun DocListItem.result(
    outcome: String,
    detail: String? = null,
) = subject.result(outcome, detail)

/**
 * A command that changes the library, in two steps. [plan] works out what to do from a
 * [LibraryReads] (which documents, which values, validated), and only [apply] gets a
 * [LibraryWrites]. `--dry-run` runs [plan] and prints its [preview]: it asks the gate only for
 * reading, so it works where the settings allow reading only, and has nothing to write with.
 */
internal abstract class WriteCommand<P>(
    name: String,
    summary: String,
    examples: List<Example> = emptyList(),
) : NpnCommand(name, summary, examples) {
    private val dryRun by option(
        "--dry-run",
        help = "Print what would change, and change nothing. Works where the command line may only read.",
    ).flag()
    private val yes by option("--yes", help = "Go ahead with a change to more than $BULK_LIMIT documents.").flag()

    /** Set by [each] and [all] when the library refused a change: what the exit code then says. */
    private var refused: MetadataWriteBlocked? = null

    final override suspend fun run() {
        if (dryRun) {
            cli.gate.reading { library ->
                val plan = plan(library)
                try {
                    report(preview(plan))
                } finally {
                    cleanUp(plan)
                }
            }
        } else {
            change()
        }
    }

    private suspend fun change() =
        cli.gate.writing { library ->
            val plan = plan(library)
            try {
                val size = size(plan)
                if (size > BULK_LIMIT && !yes) {
                    throw CliFailure(
                        Exit.NEEDS_YES,
                        "This changes $size documents; pass --yes to go ahead, or --dry-run to look.",
                    )
                }
                val results = apply(library, plan)
                // The command and how much it touched; never a name, a tag or a path.
                cli.log.info("Command line: $commandName on $size item(s), ${results.count { it.failed }} failed")
                report(results)
            } finally {
                cleanUp(plan)
            }
        }

    protected abstract suspend fun plan(library: LibraryReads): P

    /** What [apply] would do with [plan], one result per item. */
    protected abstract fun preview(plan: P): List<ResultJson>

    /**
     * Carry [plan] out: one result per item, a failed item included, so what was done is reported
     * however far the command got. [each] and [all] turn a failure into its items' results.
     */
    protected abstract suspend fun apply(
        library: LibraryWrites,
        plan: P,
    ): List<ResultJson>

    /** How many documents [plan] changes, for the bulk limit. */
    protected abstract fun size(plan: P): Int

    /** Let go of what [plan] holds (a temporary file); after the command, whatever became of it. */
    protected open fun cleanUp(plan: P) = Unit

    /**
     * [change] for each of [items] in turn, its failure that item's alone. Once the library refuses
     * changes, the items after are not tried, and say so.
     */
    protected suspend fun <T> each(
        items: List<T>,
        subject: (T) -> Subject,
        change: suspend (T) -> ResultJson,
    ): List<ResultJson> =
        items.map { item ->
            refused?.let { block -> return@map subject(item).result(ResultJson.FAILED, notTried(block)) }
            runCatchingCancellable { change(item) }.getOrElse { failure -> failed(subject(item), failure) }
        }

    /**
     * [change] over all of [items] at once, as one journal transaction: done for each, or failed for
     * each. Once the library refuses changes, it is not tried, and says so.
     */
    protected suspend fun <T> all(
        items: List<T>,
        subject: (T) -> Subject,
        change: suspend () -> Unit,
    ): List<ResultJson> {
        if (items.isEmpty()) return emptyList()
        refused?.let { block -> return items.map { subject(it).result(ResultJson.FAILED, notTried(block)) } }
        return runCatchingCancellable { change() }.fold(
            onSuccess = { items.map { item -> subject(item).result(ResultJson.DONE) } },
            onFailure = { failure -> items.map { item -> failed(subject(item), failure) } },
        )
    }

    /** [failure] as [subject]'s result, in the few words a user can act on. */
    protected fun failed(
        subject: Subject,
        failure: Throwable,
        prefix: String = "",
    ): ResultJson {
        val why =
            when (failure) {
                is MetadataWriteBlocked -> {
                    refused = failure
                    "the library refuses changes now (${failure.block.wire})"
                }

                is CliFailure, is IllegalArgumentException -> {
                    failure.reason()
                }

                else -> {
                    cli.log.warn("Command line: $commandName failed on an item", failure)
                    failure.reason()
                }
            }
        return subject.result(ResultJson.FAILED, prefix + why)
    }

    private fun notTried(block: MetadataWriteBlocked) =
        "not tried: the library refuses changes now (${block.block.wire})"

    /**
     * Print [results] and end with their exit code. An item the library refused, or did not let the
     * command try, makes it [Exit.WRITE_BLOCKED] whatever became of the others: the one exit code that
     * says to stop writing.
     */
    private fun report(results: List<ResultJson>) {
        printResults(results, dryRun)
        val blocked = refused
        val failure =
            if (blocked != null) {
                val undone = results.count { it.failed }
                CliFailure(
                    Exit.WRITE_BLOCKED,
                    "The library refuses changes now (${blocked.block.wire}): " +
                        "$undone of ${results.size} were not done.",
                )
            } else {
                failureOf(results)
            }
        failure?.let { throw it }
    }

    private companion object {
        /** A write over more documents than this needs `--yes`. */
        const val BULK_LIMIT = 25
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
