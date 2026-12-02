package dev.npn.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import dev.npn.core.app.DocListItem
import dev.npn.core.app.ImportFailure
import dev.npn.core.app.ImportOutcome
import dev.npn.core.app.RelocationOutcome
import dev.npn.core.util.runCatchingCancellable
import java.nio.file.Files
import java.nio.file.Path

private const val DOCS_HELP = "Document ids, or their first 8 or more hex digits. \"-\" reads ids from stdin."

private fun done(
    item: DocListItem,
    detail: String? = null,
) = ResultJson(item.doc.docId, ResultJson.DONE, detail)

private fun would(
    item: DocListItem,
    detail: String? = null,
) = ResultJson(item.doc.docId, ResultJson.WOULD, detail)

private fun unchanged(
    item: DocListItem,
    detail: String,
) = ResultJson(item.doc.docId, ResultJson.UNCHANGED, detail)

/** Documents and what to do to each: the plan of every command that changes documents it is given. */
internal class DocumentsPlan<T>(
    val change: T,
    /** The documents the change does something to. */
    val affected: List<DocListItem>,
    /** The documents it leaves as they are, each with why. */
    val skipped: List<Pair<DocListItem, String>> = emptyList(),
) {
    inline fun results(outcome: (DocListItem) -> ResultJson): List<ResultJson> =
        affected.map(outcome) + unchangedResults()

    fun unchangedResults(): List<ResultJson> = skipped.map { (item, why) -> unchanged(item, why) }

    /** The affected documents' ids, for a change made to all of them at once. */
    val ids: List<String> get() = affected.map { it.doc.docId }
}

private val docId: (DocListItem) -> String = { it.doc.docId }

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
    private val tags by option("--tag", help = "Add this tag to what was imported. Repeatable.").multiple()
    private val sets by option(
        "--set",
        metavar = "key=value",
        help = "Set this field on what was imported. Repeatable.",
    ).multiple()

    override suspend fun plan(library: LibraryReads): ImportPlan {
        val misuse =
            when {
                name != null && files.size != 1 -> "--name goes with a single file."
                files.count { it == STDIN } > 1 -> "Stdin holds one PDF: give \"-\" once."
                else -> null
            }
        misuse?.let { throw CliFailure(Exit.USAGE, it) }
        val fields = fieldEdits(sets, library.fields())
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
        return ImportPlan(given + piped, tags.filter { it.isNotBlank() }, fields)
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
        each(plan.sources, { it.label }) { source ->
            when (val outcome = library.importPdf(source.path, source.name)) {
                is ImportOutcome.Imported -> {
                    val edited =
                        if (plan.tags.isEmpty() && plan.fields.isEmpty()) {
                            null
                        } else {
                            runCatchingCancellable {
                                library.applyEdits(listOf(outcome.docId), plan.tags, plan.fields, fillOnly = false)
                            }.exceptionOrNull()
                        }
                    // Imported either way: the result names the document, whose tags and fields can be set again.
                    edited
                        ?.let {
                            failed(
                                source.label,
                                it,
                                "imported as ${outcome.relPath}, but its tags and fields were not set: ",
                            )
                        }?.copy(id = outcome.docId)
                        ?: ResultJson(source.label, ResultJson.DONE, outcome.relPath, id = outcome.docId)
                }

                is ImportOutcome.Duplicate -> {
                    ResultJson(
                        source.label,
                        ResultJson.DUPLICATE,
                        "already in the library: ${outcome.existingPath}",
                        id = outcome.existingDocId,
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

/** `tag add`: one tag onto documents. */
internal class TagAddCommand :
    WriteCommand<DocumentsPlan<String>>(
        "add",
        "Add a tag to documents.",
        listOf(
            Example("tag add invoice 7f3a9c12 --dry-run", "See what would change."),
            Example("tag add invoice -", "Tag the documents whose ids arrive on stdin."),
        ),
    ) {
    private val tag by argument("tag", help = "The tag; made if the library has none of that name.")
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<String> {
        val name = tag.trim().ifEmpty { throw CliFailure(Exit.USAGE, "The tag is blank.") }
        val (has, lacks) =
            library.resolve(refs, cli.io).partition { item ->
                item.tags.any { it.equals(name, ignoreCase = true) }
            }
        return DocumentsPlan(name, lacks, has.map { it to "has the tag already" })
    }

    override fun preview(plan: DocumentsPlan<String>) = plan.results { would(it, "add tag ${plan.change}") }

    override fun size(plan: DocumentsPlan<String>) = plan.affected.size

    override suspend fun apply(
        library: LibraryWrites,
        plan: DocumentsPlan<String>,
    ): List<ResultJson> = all(plan.affected, docId) { library.addTag(plan.ids, plan.change) } + plan.unchangedResults()
}

/** `tag remove`: one tag off documents. The tag itself stays in the vocabulary. */
internal class TagRemoveCommand :
    WriteCommand<DocumentsPlan<String>>(
        "remove",
        "Remove a tag from documents.",
        listOf(Example("tag remove todo 7f3a9c12", "Take one tag off a document.")),
    ) {
    private val tag by argument("tag", help = "The tag to take off.")
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<String> {
        val (has, lacks) =
            library.resolve(refs, cli.io).partition { item ->
                item.tags.any { it.equals(tag.trim(), ignoreCase = true) }
            }
        val spelled =
            has.firstNotNullOfOrNull { item ->
                item.tags.firstOrNull { it.equals(tag.trim(), ignoreCase = true) }
            }
        return DocumentsPlan(spelled ?: tag.trim(), has, lacks.map { it to "does not have the tag" })
    }

    override fun preview(plan: DocumentsPlan<String>) = plan.results { would(it, "remove tag ${plan.change}") }

    override fun size(plan: DocumentsPlan<String>) = plan.affected.size

    override suspend fun apply(
        library: LibraryWrites,
        plan: DocumentsPlan<String>,
    ): List<ResultJson> =
        all(plan.affected, docId) { library.removeTag(plan.ids, plan.change) } + plan.unchangedResults()
}

/** `set`: field values on documents, as one change. */
internal class SetCommand :
    WriteCommand<DocumentsPlan<Map<String, String?>>>(
        "set",
        "Set or clear fields on documents (key=value; key= clears).",
        listOf(
            Example("set 7f3a9c12 correspondent=Acme docDate=2026-03-01", "Set two fields at once."),
            Example("set 7f3a9c12 notes= --dry-run", "See what clearing a field would do."),
            Example("set 7f3a9c12 title=\"Water bill March\" --fill-only", "Only where the document has no value yet."),
        ),
    ) {
    private val arguments by argument(
        "doc|key=value",
        help = "Documents (ids or prefixes), and the fields to set as key=value.",
    ).multiple(required = true)
    private val fillOnly by option("--fill-only", help = "Write only the fields a document has no value for.").flag()

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Map<String, String?>> {
        val (assignments, refs) = arguments.partition { '=' in it }
        if (assignments.isEmpty()) throw CliFailure(Exit.USAGE, "Give at least one key=value.")
        val edits = fieldEdits(assignments, library.fields())
        val (hidden, shown) = library.resolve(refs, cli.io).partition { it.doc.trashed || it.doc.deleted }
        return DocumentsPlan(edits, shown, hidden.map { it to "in the trash" })
    }

    override fun preview(plan: DocumentsPlan<Map<String, String?>>) =
        plan.results {
            would(
                it,
                plan.change.entries.joinToString("; ") { (key, value) ->
                    value?.let { "$key = $it" }
                        ?: "clear $key"
                },
            )
        }

    override fun size(plan: DocumentsPlan<Map<String, String?>>) = plan.affected.size

    override suspend fun apply(
        library: LibraryWrites,
        plan: DocumentsPlan<Map<String, String?>>,
    ): List<ResultJson> =
        all(plan.affected, docId) { library.applyEdits(plan.ids, emptyList(), plan.change, fillOnly) } +
            plan.unchangedResults()
}

/** `mark`: the reviewed marker. */
internal class MarkCommand :
    WriteCommand<DocumentsPlan<Boolean>>(
        "mark",
        "Mark documents reviewed or unreviewed.",
        listOf(Example("mark reviewed 7f3a9c12", "Take a document out of the inbox.")),
    ) {
    private val state by argument("reviewed|unreviewed").choice("reviewed" to true, "unreviewed" to false)
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Boolean> {
        val (same, other) = library.resolve(refs, cli.io).partition { it.doc.reviewed == state }
        return DocumentsPlan(state, other, same.map { it to "is so already" })
    }

    override fun preview(plan: DocumentsPlan<Boolean>) =
        plan.results {
            would(it, if (plan.change) "mark reviewed" else "mark unreviewed")
        }

    override fun size(plan: DocumentsPlan<Boolean>) = plan.affected.size

    override suspend fun apply(
        library: LibraryWrites,
        plan: DocumentsPlan<Boolean>,
    ): List<ResultJson> =
        all(plan.affected, docId) { library.setReviewed(plan.ids, plan.change) } + plan.unchangedResults()
}

/** `rename` and `move`: a document's file name, or its folder. The new place is journaled and the file follows. */
internal class RelocateCommand(
    name: String,
    summary: String,
    examples: List<Example>,
    private val targetHelp: String,
    private val relocate: suspend LibraryWrites.(docId: String, target: String) -> RelocationOutcome,
) : WriteCommand<DocumentsPlan<String>>(name, summary, examples) {
    private val ref by argument("doc", help = "A document id, or its first 8 or more hex digits.")
    private val target by argument("target", help = targetHelp)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<String> {
        val item = library.resolve(listOf(ref), cli.io).single()
        val hidden = item.doc.trashed || item.doc.missing || item.doc.deleted
        return if (hidden) {
            DocumentsPlan(
                target,
                emptyList(),
                listOf(item to "has no file in the library now"),
            )
        } else {
            DocumentsPlan(target, listOf(item))
        }
    }

    override fun preview(plan: DocumentsPlan<String>) =
        plan.results {
            would(it, "$commandName ${it.doc.relPath} to ${plan.change}")
        }

    override fun size(plan: DocumentsPlan<String>) = plan.affected.size

    override suspend fun apply(
        library: LibraryWrites,
        plan: DocumentsPlan<String>,
    ): List<ResultJson> =
        each(plan.affected, docId) { item ->
            when (library.relocate(item.doc.docId, plan.change)) {
                RelocationOutcome.MOVED -> {
                    done(item)
                }

                RelocationOutcome.UNCHANGED -> {
                    unchanged(item, "is there already")
                }

                RelocationOutcome.TAKEN -> {
                    ResultJson(item.doc.docId, ResultJson.FAILED, "another file has that name")
                }

                RelocationOutcome.INVALID_NAME -> {
                    ResultJson(
                        item.doc.docId,
                        ResultJson.FAILED,
                        "not a place the library can hold a document",
                    )
                }
            }
        } + plan.unchangedResults()
}

internal fun renameCommand() =
    RelocateCommand(
        "rename",
        "Give a document's file a new name, in its folder.",
        listOf(Example("rename 7f3a9c12 \"2026-03 water bill.pdf\"", "Rename the file; .pdf is added when missing.")),
        "The new file name.",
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
    WriteCommand<DocumentsPlan<Unit>>(
        "trash",
        "Move documents to the trash. The app purges the trash after its retention; restore undoes this.",
        listOf(Example("trash 7f3a9c12 --dry-run", "See what would go to the trash.")),
    ) {
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Unit> {
        val (gone, shown) = library.resolve(refs, cli.io).partition { it.doc.trashed || it.doc.deleted }
        return DocumentsPlan(Unit, shown, gone.map { it to "in the trash already" })
    }

    override fun preview(plan: DocumentsPlan<Unit>) =
        plan.results {
            would(it, "move to the trash: ${it.doc.displayTitle}")
        }

    override fun size(plan: DocumentsPlan<Unit>) = plan.affected.size

    override suspend fun apply(
        library: LibraryWrites,
        plan: DocumentsPlan<Unit>,
    ): List<ResultJson> =
        each(plan.affected, docId) { item ->
            if (library.trash(item.doc.docId)) done(item) else unchanged(item, "in the trash already")
        } + plan.unchangedResults()
}

/** `restore`: documents out of the trash, back to where they were. */
internal class RestoreCommand :
    WriteCommand<DocumentsPlan<Unit>>(
        "restore",
        "Bring documents back from the trash.",
        listOf(Example("restore 7f3a9c12", "Undo a trash.")),
    ) {
    private val refs by argument("doc", help = DOCS_HELP).multiple(required = true)

    override suspend fun plan(library: LibraryReads): DocumentsPlan<Unit> {
        val (trashed, others) = library.resolve(refs, cli.io).partition { it.doc.trashed }
        return DocumentsPlan(Unit, trashed, others.map { it to "not in the trash" })
    }

    override fun preview(plan: DocumentsPlan<Unit>) = plan.results { would(it, "restore: ${it.doc.displayTitle}") }

    override fun size(plan: DocumentsPlan<Unit>) = plan.affected.size

    /**
     * All of them in one restore, as the app's trash screen restores a selection; then each is
     * looked up again, since the count of those that failed does not say which.
     */
    override suspend fun apply(
        library: LibraryWrites,
        plan: DocumentsPlan<Unit>,
    ): List<ResultJson> {
        if (plan.affected.isEmpty()) return plan.unchangedResults()
        val unrestored =
            runCatchingCancellable { library.restore(plan.ids) }.getOrElse { failure ->
                return plan.affected.map { failed(it.doc.docId, failure) } + plan.unchangedResults()
            }
        return plan.affected.map { item ->
            val now = if (unrestored == 0) null else library.document(item.doc.docId)
            if (now?.doc?.trashed == true) {
                ResultJson(item.doc.docId, ResultJson.FAILED, "could not be restored")
            } else {
                done(item)
            }
        } + plan.unchangedResults()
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
        each(listOf(LIBRARY), { it }) {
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
