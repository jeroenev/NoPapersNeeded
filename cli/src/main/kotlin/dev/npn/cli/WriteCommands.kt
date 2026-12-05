package dev.npn.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.arguments.validate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import dev.npn.core.app.DocListItem
import dev.npn.core.app.ImportFailure
import dev.npn.core.app.ImportOutcome
import dev.npn.core.app.RelocationOutcome
import dev.npn.core.fs.NpnPaths
import dev.npn.core.model.FieldKeys
import dev.npn.core.util.runCatchingCancellable
import java.nio.file.Files
import java.nio.file.Path

private const val DOCS_HELP = "Document ids, or their first 8 or more hex digits. \"-\" reads ids from stdin."

/** Why a metadata write leaves a document in the trash alone, as the app does: it shows none of them. */
private const val IN_TRASH = "in the trash"

/** Documents and what to do to each: the plan of every command that changes documents it is given. */
internal class DocumentsPlan<T>(
    /** The documents the change does something to, each with what it does. */
    val planned: List<Pair<DocListItem, T>>,
    /** The documents it leaves as they are, each with why. */
    val skipped: List<Pair<DocListItem, String>> = emptyList(),
    /** The references given that name no document, or several: failed items, the rest done all the same. */
    val unresolved: List<Unresolved> = emptyList(),
) {
    /** The results of the items the change does nothing to: the documents [skipped], then the [unresolved]. */
    fun untouchedResults(): List<ResultJson> =
        skipped.map { (item, why) -> item.result(ResultJson.UNCHANGED, why) } + unresolved.map { it.result() }
}

/** [Resolution.documents] with the ones in the trash set apart, each with why a metadata write leaves it alone. */
private fun Resolution.outOfTrash(): Pair<List<DocListItem>, List<Pair<DocListItem, String>>> {
    val (trashed, shown) = documents.partition { it.doc.trashed }
    return shown to trashed.map { it to IN_TRASH }
}

/**
 * A command that changes documents it is given ([DocumentsPlan]): the dry run, the bulk count and the
 * results of the documents it leaves alone are the same for each; [change] is what it does.
 */
internal abstract class DocumentsWriteCommand<T>(
    name: String,
    summary: String,
    examples: List<Example>,
) : WriteCommand<DocumentsPlan<T>>(name, summary, examples) {
    /** What [change] does to [item], in a few words: the dry run's detail, and a done result's. */
    protected abstract fun describe(
        item: DocListItem,
        change: T,
    ): String

    /** Carry out [planned], one result each. */
    protected abstract suspend fun change(
        library: LibraryWrites,
        planned: List<Pair<DocListItem, T>>,
    ): List<ResultJson>

    final override fun preview(plan: DocumentsPlan<T>): List<ResultJson> =
        plan.planned.map { (item, change) -> item.result(ResultJson.WOULD, describe(item, change)) } +
            plan.untouchedResults()

    final override fun size(plan: DocumentsPlan<T>): Int = plan.planned.size

    final override suspend fun apply(
        library: LibraryWrites,
        plan: DocumentsPlan<T>,
    ): List<ResultJson> = change(library, plan.planned) + plan.untouchedResults()

    /**
     * [planned] grouped by what they get, each group written at once by [write] (one journal
     * transaction): done for each document of a group, or failed for each.
     */
    protected suspend fun byChange(
        planned: List<Pair<DocListItem, T>>,
        write: suspend (ids: List<String>, change: T) -> Unit,
    ): List<ResultJson> {
        val results = ArrayList<ResultJson>(planned.size)
        for ((change, items) in planned.groupBy({ it.second }, { it.first })) {
            // Each group after one the library refused is not tried: the results so far carry the refusal.
            val refused = results.refusal()
            results +=
                if (refused != null) {
                    items.map { it.subject.notTried(refused) }
                } else {
                    runCatchingCancellable { write(items.map { it.doc.docId }, change) }.fold(
                        onSuccess = { items.map { item -> item.result(ResultJson.DONE, describe(item, change)) } },
                        onFailure = { failure -> items.map { failed(it.subject, failure) } },
                    )
                }
        }
        return results
    }

    /** [planned] one document at a time, as [WriteCommand.each] does. */
    protected suspend fun each(
        planned: List<Pair<DocListItem, T>>,
        change: suspend (DocListItem, T) -> ResultJson,
    ): List<ResultJson> = each(planned, { it.first.subject }) { (item, value) -> change(item, value) }
}

/** What an import takes in: a file, given by its path or copied from stdin into a temporary one. */
internal class ImportSource(
    val label: String,
    val name: String,
    val path: Path,
    /** Whether [path] is a temporary copy of stdin, which the command deletes when it is done. */
    val temporary: Boolean,
)

internal class ImportPlan(
    val sources: List<ImportSource>,
    val tags: List<String>,
    val fields: Map<String, String?>,
)

/** `import`: PDFs into the library. The source file is never deleted. */
internal class ImportCommand :
    WriteCommand<ImportPlan>(
        "import",
        "Import PDF files into the library. The source files are left where they are.",
        listOf(
            Example(
                "import ~/Downloads/bill.pdf --tag invoice --set correspondent=Acme",
                "Import a file with a tag and a field.",
            ),
            Example(
                "import --name scan.pdf - < scan.pdf",
                "Import a PDF from stdin (needed in a sandbox that cannot see the file).",
            ),
        ),
    ) {
    private val files by argument("file", help = "PDF files; \"-\" is one PDF on stdin.").multiple(required = true)
    private val name by option("--name", help = "The file name in the library, for a single file or stdin.")
        .textValue()
    private val tags by option(
        "--tag",
        help = "Add this tag to what was imported. Repeatable. Not added to a file the library has already.",
    ).textValue().multiple()
    private val sets by option(
        "--set",
        metavar = "key=value",
        help = "Set this field on what was imported. Repeatable. Not set on a file the library has already.",
    ).assignments()

    override suspend fun plan(library: LibraryReads): ImportPlan {
        val misuse =
            when {
                name != null && files.size != 1 -> "--name goes with a single file."
                files.count { it == STDIN } > 1 -> "Stdin holds one PDF: give \"-\" once."
                else -> null
            }
        misuse?.let { throw CliFailure(Exit.USAGE, it) }
        val fields = fieldEdits(sets, library.fields())
        val typed = tags.map { it.trim() }.filter { it.isNotEmpty() }
        val tagged = if (typed.isEmpty()) emptyList() else library.tagNames().spell(typed)
        val given =
            files.filter { it != STDIN }.map { file ->
                val path = cli.io.cwd.resolve(file)
                if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
                    throw CliFailure(Exit.USAGE, "$path is not a file this command can read.")
                }
                ImportSource(file, name ?: path.fileName.toString(), path, temporary = false)
            }
        // Last, once nothing else can refuse the command: stdin goes to a temporary file, never into memory.
        val piped = if (STDIN in files) listOf(stdinSource()) else emptyList()
        return ImportPlan(given + piped, tagged, fields)
    }

    private fun stdinSource(): ImportSource {
        val copy = Files.createTempFile("npn-import-", ".pdf")
        try {
            Files.newOutputStream(copy).use { cli.io.stdin.transferTo(it) }
        } catch (e: java.io.IOException) {
            Files.deleteIfExists(copy)
            throw CliFailure(Exit.FAILED, "Stdin could not be read: ${e.message}", e)
        }
        return ImportSource("stdin", name ?: "imported.pdf", copy, temporary = true)
    }

    override fun cleanUp(plan: ImportPlan) {
        plan.sources.filter { it.temporary }.forEach { Files.deleteIfExists(it.path) }
    }

    override fun preview(plan: ImportPlan): List<ResultJson> =
        plan.sources.map { ResultJson(it.label, ResultJson.WOULD, "import as ${it.name}") }

    override fun size(plan: ImportPlan): Int = plan.sources.size

    override suspend fun apply(
        library: LibraryWrites,
        plan: ImportPlan,
    ): List<ResultJson> =
        each(plan.sources, { Subject(it.label) }) { source ->
            when (val outcome = library.importPdf(source.path, source.name)) {
                is ImportOutcome.Imported -> {
                    val imported = Subject(source.label, outcome.docId)
                    val edited =
                        if (plan.tags.isEmpty() && plan.fields.isEmpty()) {
                            null
                        } else {
                            runCatchingCancellable {
                                library.applyEdits(listOf(outcome.docId), plan.tags, plan.fields, fillOnly = false)
                            }.exceptionOrNull()
                        }
                    // Imported either way: the result names the document, whose tags and fields can be set again.
                    edited?.let {
                        failed(imported, it, "imported as ${outcome.relPath}, but its tags and fields were not set: ")
                    } ?: imported.result(ResultJson.DONE, outcome.relPath)
                }

                is ImportOutcome.Duplicate -> {
                    val untouched =
                        if (plan.tags.isEmpty() && plan.fields.isEmpty()) "" else "; its tags and fields were not set"
                    Subject(source.label, outcome.existingDocId).result(
                        ResultJson.DUPLICATE,
                        "already in the library: ${outcome.existingPath}$untouched",
                    )
                }

                is ImportOutcome.Failed -> {
                    ResultJson(source.label, ResultJson.FAILED, importFailure(outcome.reason))
                }
            }
        }

    private fun importFailure(reason: ImportFailure): String =
        when (reason) {
            ImportFailure.EMPTY_FILE -> "the file is empty"
            ImportFailure.UNREADABLE_IMAGES -> "the images could not be made into a PDF"
            ImportFailure.COPY_FAILED -> "the file could not be copied into the library"
            ImportFailure.SUPERSEDED -> "an earlier version of a document that is no longer shown"
        }
}

/** `tag add`: one tag onto documents, as the library spells it. */
internal class TagAddCommand :
    DocumentsWriteCommand<String>(
        "add",
        "Add a tag to documents.",
        listOf(
            Example("tag add invoice 7f3a9c12 --dry-run", "See what would change."),
            Example("tag add invoice -", "Tag the documents whose ids arrive on stdin."),
        ),
    ) {
    private val tag by argument(
        "tag",
        help =
            "The tag; made if the library has none of that name. " +
                "One the library has in another case is used as the library spells it.",
    )
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<String> {
        val typed = tag.trim().ifEmpty { throw CliFailure(Exit.USAGE, "The tag is blank.") }
        val name = library.tagNames().spell(typed)
        val found = library.resolveEach(refs, cli.io)
        val (shown, trashed) = found.outOfTrash()
        val (has, lacks) = shown.partition { item -> item.tags.any { it.equals(name, ignoreCase = true) } }
        return DocumentsPlan(
            lacks.map { it to name },
            trashed + has.map { it to "has the tag already" },
            found.unresolved,
        )
    }

    override fun describe(
        item: DocListItem,
        change: String,
    ) = "add tag $change"

    override suspend fun change(
        library: LibraryWrites,
        planned: List<Pair<DocListItem, String>>,
    ) = byChange(planned) { ids, name -> library.addTag(ids, name) }
}

/** `tag remove`: one tag off documents, in whatever case each carries it. The tag itself stays in the vocabulary. */
internal class TagRemoveCommand :
    DocumentsWriteCommand<Set<String>>(
        "remove",
        "Remove a tag from documents, in whatever case each has it.",
        listOf(Example("tag remove todo 7f3a9c12", "Take one tag off a document.")),
    ) {
    private val tag by argument("tag", help = "The tag to take off.")
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Set<String>> {
        val typed = tag.trim().ifEmpty { throw CliFailure(Exit.USAGE, "The tag is blank.") }
        val found = library.resolveEach(refs, cli.io)
        val (shown, trashed) = found.outOfTrash()
        // Each document's own spelling: the library removes a tag only as it is spelled.
        val spelled = shown.map { item -> item to item.tags.filter { it.equals(typed, ignoreCase = true) }.toSet() }
        val (has, lacks) = spelled.partition { (_, spellings) -> spellings.isNotEmpty() }
        return DocumentsPlan(
            has,
            trashed +
                lacks.map { (item, _) ->
                    item to "does not have the tag"
                },
            found.unresolved,
        )
    }

    override fun describe(
        item: DocListItem,
        change: Set<String>,
    ) = "remove tag ${change.joinToString(", ")}"

    override suspend fun change(
        library: LibraryWrites,
        planned: List<Pair<DocListItem, Set<String>>>,
    ) = byChange(planned) { ids, spellings -> spellings.forEach { library.removeTag(ids, it) } }
}

/** `set`: field values on documents, as one change. */
internal class SetCommand :
    DocumentsWriteCommand<Map<String, String?>>(
        "set",
        "Set or clear fields on documents (key=value; key= clears).",
        listOf(
            Example("set correspondent=Acme docDate=2026-03-01 7f3a9c12", "Set two fields at once."),
            Example("set notes= 7f3a9c12 --dry-run", "See what clearing a field would do."),
            Example("set title=\"Water bill March\" 7f3a9c12 --fill-only", "Only where the document has no value yet."),
        ),
    ) {
    private val arguments by argument(
        "key=value|doc",
        help = "The fields to set as key=value, and the documents (ids or prefixes), in any order.",
    ).multiple(required = true).validate { given ->
        val assignments = given.filter { '=' in it }.map { assignment(it) ?: fail("\"$it\" is not key=value.") }
        repeatedKey(assignments.map { it.first })?.let { fail(givenTwice(it)) }
    }
    private val fillOnly by option(
        "--fill-only",
        help = "Write only the fields a document has no value for; never clears one.",
    ).flag()

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Map<String, String?>> {
        val (assignments, refs) = arguments.partition { '=' in it }
        if (assignments.isEmpty()) throw CliFailure(Exit.USAGE, "Give at least one key=value.")
        // Each one is key=value, and names its field once: the argument's check said so.
        val edits = fieldEdits(assignments.mapNotNull(::assignment), library.fields())
        val clears = edits.filterValues { it == null }.keys
        if (fillOnly && clears.isNotEmpty()) {
            throw CliFailure(
                Exit.USAGE,
                "--fill-only never clears a field: leave out ${clears.joinToString(" ") { "$it=" }}, or --fill-only.",
            )
        }
        val found = library.resolveEach(refs, cli.io)
        val (shown, trashed) = found.outOfTrash()
        // What each document gets: only the values it does not have, so a value it has already is not written again.
        val (changing, same) =
            shown
                .map { item -> item to if (fillOnly) fillable(item, edits) else differing(item, edits) }
                .partition { (_, values) -> values.isNotEmpty() }
        val why = if (fillOnly) ALREADY_FILLED else "is so already"
        return DocumentsPlan(changing, trashed + same.map { (item, _) -> item to why }, found.unresolved)
    }

    /** The part of [edits] `--fill-only` writes to [item], as core decides it: values for fields it has none for. */
    private fun fillable(
        item: DocListItem,
        edits: Map<String, String?>,
    ): Map<String, String?> = edits.filter { (key, value) -> value != null && item.valueOf(key) == null }

    /** The part of [edits] that changes [item]: values it lacks (both canonical), and clears of values it has. */
    private fun differing(
        item: DocListItem,
        edits: Map<String, String?>,
    ): Map<String, String?> = edits.filter { (key, value) -> item.valueOf(key) != value }

    private fun DocListItem.valueOf(key: String): String? =
        doc.fields.entries
            .firstOrNull { FieldKeys.sameKey(it.key, key) }
            ?.value

    override fun describe(
        item: DocListItem,
        change: Map<String, String?>,
    ) = change.entries.joinToString("; ") { (key, value) -> value?.let { "$key = $it" } ?: "clear $key" }

    override suspend fun change(
        library: LibraryWrites,
        planned: List<Pair<DocListItem, Map<String, String?>>>,
    ): List<ResultJson> {
        val results = byChange(planned) { ids, values -> library.applyEdits(ids, emptyList(), values, fillOnly) }
        if (!fillOnly) return results
        // Core decides what to fill under its lock, against the document as it is then: say what it filled.
        val values = planned.associate { (item, change) -> item.doc.docId to change }
        val live = library.liveDocuments(values.keys.toList()).associateBy { it.doc.docId }
        return results.map { result ->
            val id = result.id
            if (result.outcome != ResultJson.DONE || id == null) return@map result
            // Trashed meanwhile, it is no longer among the live ones.
            val now = live[id] ?: library.document(id) ?: return@map result
            val wrote = values.getValue(id).filter { (key, value) -> now.valueOf(key) == value }
            if (wrote.isEmpty()) {
                now.result(ResultJson.UNCHANGED, ALREADY_FILLED)
            } else {
                now.result(ResultJson.DONE, describe(now, wrote))
            }
        }
    }

    private companion object {
        const val ALREADY_FILLED = "has a value for each of these fields already"
    }
}

/** `mark`: the reviewed marker. */
internal class MarkCommand :
    DocumentsWriteCommand<Boolean>(
        "mark",
        "Mark documents reviewed or unreviewed.",
        listOf(Example("mark reviewed 7f3a9c12", "Take a document out of the inbox.")),
    ) {
    private val state by argument("reviewed|unreviewed").choice("reviewed" to true, "unreviewed" to false)
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Boolean> {
        val found = library.resolveEach(refs, cli.io)
        val (shown, trashed) = found.outOfTrash()
        val (same, other) = shown.partition { it.doc.reviewed == state }
        return DocumentsPlan(other.map { it to state }, trashed + same.map { it to "is so already" }, found.unresolved)
    }

    override fun describe(
        item: DocListItem,
        change: Boolean,
    ) = if (change) "mark reviewed" else "mark unreviewed"

    override suspend fun change(
        library: LibraryWrites,
        planned: List<Pair<DocListItem, Boolean>>,
    ) = byChange(planned) { ids, reviewed -> library.setReviewed(ids, reviewed) }
}

/** `rename` and `move`: a document's file name, or its folder. The new place is journaled and the file follows. */
internal class RelocateCommand(
    name: String,
    summary: String,
    examples: List<Example>,
    private val targetHelp: String,
    /** Why [target] is no target at all, a mistake in the command line; null for one worth trying. */
    private val misuse: (target: String) -> String? = { null },
    private val relocate: suspend LibraryWrites.(docId: String, target: String) -> RelocationOutcome,
) : DocumentsWriteCommand<String>(name, summary, examples) {
    private val ref by argument("doc", help = "A document id, or its first 8 or more hex digits.")
    private val target by argument("target", help = targetHelp)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<String> {
        misuse(target)?.let { throw CliFailure(Exit.USAGE, it) }
        val item = library.resolveSingle(listOf(ref), cli.io, oneDocument(commandName))
        return if (item.doc.trashed || item.doc.missing) {
            DocumentsPlan(emptyList(), listOf(item to "has no file in the library now"))
        } else {
            DocumentsPlan(listOf(item to target))
        }
    }

    override fun describe(
        item: DocListItem,
        change: String,
    ) = "$commandName ${item.doc.relPath} to $change"

    override suspend fun change(
        library: LibraryWrites,
        planned: List<Pair<DocListItem, String>>,
    ) = each(planned) { item, target ->
        when (library.relocate(item.doc.docId, target)) {
            RelocationOutcome.MOVED -> item.result(ResultJson.DONE, describe(item, target))
            RelocationOutcome.UNCHANGED -> item.result(ResultJson.UNCHANGED, "is there already")
            RelocationOutcome.TAKEN -> item.result(ResultJson.FAILED, "another file has that name")
            RelocationOutcome.INVALID_NAME -> item.result(ResultJson.FAILED, NO_PLACE)
        }
    }
}

private const val NO_PLACE = "not a place the library can hold a document"

internal fun renameCommand() =
    RelocateCommand(
        "rename",
        "Give a document's file a new name, in its folder.",
        listOf(Example("rename 7f3a9c12 \"2026-03 water bill.pdf\"", "Rename the file; .pdf is added when missing.")),
        "The new file name.",
        misuse = { target ->
            // As the library makes a file name of it: one that keeps nothing is no name.
            if (NpnPaths.sanitizeFileName(target.trim()).isEmpty()) "The new file name is blank." else null
        },
    ) { docId, target -> rename(docId, target) }

internal fun moveCommand() =
    RelocateCommand(
        "move",
        "Move a document's file into another folder of the library.",
        listOf(Example("move 7f3a9c12 Bills/2026", "Move the file; the folder is relative to the library.")),
        "The folder, relative to the library folder.",
    ) { docId, target -> move(docId, target) }

/** `trash`: documents into the library's trash, from which `restore` brings them back. */
internal class TrashCommand :
    DocumentsWriteCommand<Unit>(
        "trash",
        "Move documents to the trash. The app purges the trash after its retention; restore undoes this.",
        listOf(Example("trash 7f3a9c12 --dry-run", "See what would go to the trash.")),
    ) {
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Unit> {
        val found = library.resolveEach(refs, cli.io)
        val (trashed, shown) = found.documents.partition { it.doc.trashed }
        return DocumentsPlan(shown.map { it to Unit }, trashed.map { it to "in the trash already" }, found.unresolved)
    }

    override fun describe(
        item: DocListItem,
        change: Unit,
    ) = "move to the trash: ${item.doc.displayTitle}"

    override suspend fun change(
        library: LibraryWrites,
        planned: List<Pair<DocListItem, Unit>>,
    ) = each(planned) { item, _ ->
        if (library.trash(item.doc.docId)) {
            item.result(ResultJson.DONE, describe(item, Unit))
        } else {
            item.result(ResultJson.UNCHANGED, "in the trash already")
        }
    }
}

/** `restore`: documents out of the trash, back to where they were. */
internal class RestoreCommand :
    DocumentsWriteCommand<Unit>(
        "restore",
        "Bring documents back from the trash.",
        listOf(Example("restore 7f3a9c12", "Undo a trash.")),
    ) {
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Unit> {
        val found = library.resolveEach(refs, cli.io)
        val (trashed, others) = found.documents.partition { it.doc.trashed }
        return DocumentsPlan(trashed.map { it to Unit }, others.map { it to "not in the trash" }, found.unresolved)
    }

    override fun describe(
        item: DocListItem,
        change: Unit,
    ) = "restore: ${item.doc.displayTitle}"

    /** One document at a time, each looked at again after: done only when it is back. */
    override suspend fun change(
        library: LibraryWrites,
        planned: List<Pair<DocListItem, Unit>>,
    ) = each(planned) { item, _ ->
        library.restore(item.doc.docId)
        val now = library.document(item.doc.docId)?.takeUnless { it.doc.deleted }
        when {
            now == null -> item.result(ResultJson.FAILED, "can no longer be found")
            now.doc.trashed -> item.result(ResultJson.FAILED, "could not be restored")
            else -> item.result(ResultJson.DONE, describe(item, Unit))
        }
    }
}

/** `rescan`: look at the library folder again, for files changed outside the app. */
internal class RescanCommand :
    WriteCommand<Unit>(
        "rescan",
        "Scan the library folder for files added, moved or removed outside the app.",
        listOf(Example("rescan", "Pick up changes made to the folder directly.")),
    ) {
    override suspend fun plan(library: LibraryReads) = Unit

    override fun preview(plan: Unit) = listOf(ResultJson(LIBRARY, ResultJson.WOULD, "rescan the library folder"))

    override fun size(plan: Unit) = 0

    override suspend fun apply(
        library: LibraryWrites,
        plan: Unit,
    ): List<ResultJson> =
        each(listOf(LIBRARY), { Subject(it) }) {
            val report = library.rescan()
            val detail =
                "${report.added} added, ${report.moved} moved, ${report.changed} changed, " +
                    "${report.missingCount} missing, ${report.deferred.size} still being written"
            ResultJson(LIBRARY, ResultJson.DONE, detail)
        }

    private companion object {
        const val LIBRARY = "library"
    }
}
