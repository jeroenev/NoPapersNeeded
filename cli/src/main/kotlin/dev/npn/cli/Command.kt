package dev.npn.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.NullableOption
import com.github.ajalt.clikt.parameters.options.OptionCallTransformContext
import com.github.ajalt.clikt.parameters.options.OptionDelegate
import com.github.ajalt.clikt.parameters.options.RawOption
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.validate
import dev.npn.core.app.DocListItem
import dev.npn.core.index.MetadataWriteBlocked
import dev.npn.core.index.WriteBlock
import dev.npn.core.model.FieldKeys
import dev.npn.core.util.NpnJson
import dev.npn.core.util.info
import dev.npn.core.util.reason
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.warn
import kotlinx.serialization.SerializationStrategy
import java.io.OutputStream

/** A command line a command's help and the skill show as an example, without the program's name. */
internal data class Example(
    val args: String,
    val what: String,
)

/**
 * A command's text output, what [NpnCommand.emit] hands it: lines on stdout and notes on stderr,
 * each through [terminalSafe], so no title, tag or text a document holds reaches a terminal as a
 * control sequence. The one way to the streams with text: with `--json` there is none.
 */
internal class TextOutput(
    private val io: CliIo,
) {
    fun line(text: String = "") = io.out.println(terminalSafe(text))

    /** [text] as it is, with no line end added. */
    fun print(text: String) = io.out.print(terminalSafe(text))

    /** A line on stderr, beside the output: what a script reading stdout should not get. */
    fun note(text: String) = io.err.println(terminalSafe(text))
}

/** Clikt's own messages (help, a usage error) to [this]'s streams, as every other line of text. */
internal fun CliIo.echo(
    message: String,
    newline: Boolean,
    toErr: Boolean,
) {
    val stream = if (toErr) err else out
    val safe = terminalSafe(message)
    if (newline) stream.println(safe) else stream.print(safe)
}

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

    /**
     * Print [value]: as JSON with `--json`, else as [text] writes it. The only way a command prints
     * (`CliOutputTest`): with `--json`, stdout holds that one object and stderr nothing but an error.
     */
    protected fun <T> emit(
        serializer: SerializationStrategy<T>,
        value: T,
        text: TextOutput.(T) -> Unit,
    ) {
        if (json) {
            cli.io.out.println(NpnJson.Persisted.encodeToString(serializer, value))
        } else {
            TextOutput(cli.io).text(value)
        }
    }

    /** A note on stderr in text output; with `--json`, none, as the JSON says what matters. */
    protected fun note(text: String) {
        if (!json) TextOutput(cli.io).note(text)
    }

    /** Stdout for bytes that are a file's own (`export -o -`): never text, which goes through [emit]. */
    protected val fileOut: OutputStream get() = cli.io.out

    /** One result per item, as every command that acts on items prints them: a line each, or [ResultsJson]. */
    protected fun printResults(
        results: List<ResultJson>,
        dryRun: Boolean,
    ) = emit(ResultsJson.serializer(), ResultsJson(dryRun = dryRun, results = results)) { all ->
        all.results.forEach { result ->
            val item = if (result.item.length == FULL_ID_LENGTH) result.item.take(SHORT_ID) else result.item
            line(listOfNotNull(item, result.outcome, result.detail).joinToString("  "))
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

// Checks of an option's values that need no library, so a mistake in the command line is a usage
// error (exit 2) before the library is asked for, as Clikt's own checks are.

/**
 * The option's value, refused when it is an option itself: `--tag --json` lost its value, and the
 * next option is no value for it ("--json" as a tag, with JSON never asked for).
 */
internal fun RawOption.textValue(): NullableOption<String, String> =
    convert({ localization.stringMetavar() }) { text -> notAnOption(text) }

private fun OptionCallTransformContext.notAnOption(text: String): String {
    if (text.startsWith("--")) fail("\"$text\" is an option, not a value; a value cannot start with \"--\".")
    return text
}

/** `key=value` options, each value a pair; one that is no `key=value`, or names a field named before, is refused. */
internal fun RawOption.assignments(): OptionDelegate<List<Pair<String, String>>> =
    textValue()
        .convert { text -> assignment(text) ?: fail("\"$text\" is not key=value.") }
        .multiple()
        .validate { pairs -> repeatedKey(pairs.map { it.first })?.let { fail(givenTwice(it)) } }

/** The first of [keys] that names a field one before it named, as the registry compares keys; null for none. */
internal fun repeatedKey(keys: List<String>): String? =
    keys.withIndex().firstOrNull { (at, key) -> keys.take(at).any { FieldKeys.sameKey(it, key) } }?.value

internal fun givenTwice(key: String) = "$key is given twice; give each field once."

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

    /** Not tried, as the library refused a change before: failed, for [block]. */
    fun notTried(block: WriteBlock) =
        ResultJson(item, ResultJson.FAILED, "not tried: ${refusal(block)}", id, refusedBy = block)
}

/** Why the library refused a change, in the words a result's detail uses. */
private fun refusal(block: WriteBlock) = "the library refuses changes now (${block.wire})"

/** The refusal [this] results carry, the first: the library refused a change, and refuses every one after. */
internal fun List<ResultJson>.refusal(): WriteBlock? = firstNotNullOfOrNull { it.refusedBy }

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
     * however far the command got. [each] and [all] turn a failure into its items' results; one the
     * library refused carries the refusal ([ResultJson.refusedBy]), which the exit code reads.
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
     * a change, the items after are not tried, and say so.
     */
    protected suspend fun <T> each(
        items: List<T>,
        subject: (T) -> Subject,
        change: suspend (T) -> ResultJson,
    ): List<ResultJson> {
        val results = ArrayList<ResultJson>(items.size)
        for (item in items) {
            results +=
                results.refusal()?.let { subject(item).notTried(it) }
                    ?: runCatchingCancellable { change(item) }.getOrElse { failed(subject(item), it) }
        }
        return results
    }

    /**
     * [change] over all of [items] at once, as one journal transaction: done for each, or failed for
     * each. Not tried when the library refused a change already, as [before] (the results of the
     * changes before this one) say.
     */
    protected suspend fun <T> all(
        items: List<T>,
        subject: (T) -> Subject,
        before: List<ResultJson> = emptyList(),
        change: suspend () -> Unit,
    ): List<ResultJson> {
        if (items.isEmpty()) return emptyList()
        before.refusal()?.let { block -> return items.map { subject(it).notTried(block) } }
        return runCatchingCancellable { change() }.fold(
            onSuccess = { items.map { item -> subject(item).result(ResultJson.DONE) } },
            onFailure = { failure -> items.map { item -> failed(subject(item), failure) } },
        )
    }

    /** [failure] as [subject]'s result, in the few words a user can act on; a refusal is carried in it. */
    protected fun failed(
        subject: Subject,
        failure: Throwable,
        prefix: String = "",
    ): ResultJson {
        val refused = (failure as? MetadataWriteBlocked)?.block
        val why =
            when {
                refused != null -> {
                    refusal(refused)
                }

                failure is CliFailure || failure is IllegalArgumentException -> {
                    failure.reason()
                }

                else -> {
                    cli.log.warn("Command line: $commandName failed on an item", failure)
                    failure.reason()
                }
            }
        return subject.result(ResultJson.FAILED, prefix + why).copy(refusedBy = refused)
    }

    /**
     * Print [results] and end with their exit code. An item the library refused, or did not let the
     * command try, makes it [Exit.WRITE_BLOCKED] whatever became of the others: the one exit code that
     * says to stop writing.
     */
    private fun report(results: List<ResultJson>) {
        printResults(results, dryRun)
        val blocked = results.refusal()
        val failure =
            if (blocked != null) {
                val undone = results.count { it.failed }
                CliFailure(
                    Exit.WRITE_BLOCKED,
                    "The library refuses changes now (${blocked.wire}): $undone of ${results.size} were not done.",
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
