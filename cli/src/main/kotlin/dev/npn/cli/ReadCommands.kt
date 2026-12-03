package dev.npn.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import dev.npn.core.app.DocListItem
import dev.npn.core.app.LibraryFilter
import dev.npn.core.app.LibrarySort
import dev.npn.core.app.SortField
import dev.npn.core.app.reviewQueueFilter
import dev.npn.core.model.FieldDef
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Why a document has no text: the app reads it, at import while it runs, else when it next starts. */
internal const val NO_TEXT_YET =
    "The document has no text yet: the app reads it while it runs, or the next time it starts."

/** What [command], which takes one document, says when given several. */
internal fun oneDocument(command: String) = "$command takes one document; give one id."

private const val DOC_HELP = "A document id, or its first 8 or more hex digits. \"-\" reads ids from stdin."

/** `list`: the documents a filter matches. Its options are `LibraryFilter`, so it means what the app's filter means. */
internal class ListCommand :
    ReadCommand(
        "list",
        "List documents, newest first (with -q, best match first), optionally filtered.",
        listOf(
            Example("list --json", "Every document (the first 100)."),
            Example("list --untagged --ids", "The ids of the documents with no tag."),
            Example("list --tag invoice --from docDate=2026-01-01 --to docDate=2026-03-31", "Invoices of a quarter."),
            Example("list -q \"water bill\" --limit 20", "Full-text search, best match first."),
            Example("list -q \"water bill\" --sort name", "The matches of a search, by name."),
        ),
    ) {
    private val query by option("-q", "--query", help = "Full-text search: text, file names and metadata.")
    private val tags by option("--tag", help = "Has this tag. Repeat for all of several.").multiple()
    private val anyTags by option("--any-tag", help = "Has at least one of the tags given this way.").multiple()
    private val notTags by option("--not-tag", help = "Does not have this tag.").multiple()
    private val untagged by option("--untagged", help = "Has no tag.").flag()
    private val inbox by option("--inbox", help = "Still waiting for review, as the app's inbox lists them.").flag()
    private val reviewed by option("--reviewed", help = "Marked reviewed.").flag()
    private val unreviewed by option("--unreviewed", help = "Not marked reviewed.").flag()
    private val equal by option("--field", metavar = "key=value", help = "A field has exactly this value.").multiple()
    private val from by option("--from", metavar = "key=value", help = "A field is this value or more.").multiple()
    private val to by option("--to", metavar = "key=value", help = "A field is this value or less.").multiple()
    private val missingFields by option("--missing-field", metavar = "key", help = "A field has no value.").multiple()
    private val folder by option("--folder", help = "Lies in this folder of the library, or below it.")
    private val view by option("--view", metavar = "name", help = "Start from a saved view's filter and sort.")
    private val trashed by option(
        "--trashed",
        help = "List the trash instead, last trashed first. No filter or sort goes with it.",
    ).flag()
    private val sort by option(
        "--sort",
        help = "name, created, size, or field:<key>. Without it: newest first, or with -q best match first.",
    )
    private val ascending by option("--asc", help = "Smallest or earliest first.").flag()
    private val descending by option("--desc", help = "Largest or latest first.").flag()
    private val limit by option("--limit", help = "At most this many (default $DEFAULT_LIMIT; 0 for all).")
        .int()
        .default(DEFAULT_LIMIT)
    private val offset by option("--offset", help = "Skip this many first, to page through a long list.")
        .int()
        .default(0)
    private val ids by option("--ids", help = "Print only the ids, one per line.").flag()

    override suspend fun read(library: LibraryReads) {
        val contradiction =
            when {
                reviewed && unreviewed -> {
                    "--reviewed and --unreviewed exclude each other."
                }

                ascending && descending -> {
                    "--asc and --desc exclude each other."
                }

                limit < 0 || offset < 0 -> {
                    "--limit and --offset take 0 or more."
                }

                trashed && filtersOrSorts().isNotEmpty() -> {
                    val refused = filtersOrSorts()
                    "--trashed lists the whole trash, last trashed first: " +
                        "${refused.joinToString(", ")} ${if (refused.size == 1) "does" else "do"} not go with it."
                }

                else -> {
                    null
                }
            }
        contradiction?.let { throw CliFailure(Exit.USAGE, it) }
        val all = if (trashed) library.trashed() else matching(library)
        val skipped = all.drop(offset)
        val shown = if (limit > 0) skipped.take(limit) else skipped
        val result =
            DocumentsJson(
                documents = shown.map { it.toJson(library.root) },
                total = all.size,
                truncated = offset + shown.size < all.size,
            )
        emit(DocumentsJson.serializer(), result) { listed ->
            listed.documents.forEach { println(if (ids) it.id else it.line()) }
            if (!ids) println(countLine(listed.documents.size, all.size))
        }
        if (ids && result.truncated) {
            cli.io.err.println("${countLine(shown.size, all.size)}; pass --limit 0 for all.")
        }
    }

    /** The options given that filter or sort the documents, which the trash's list has neither of. */
    private fun filtersOrSorts(): List<String> =
        listOfNotNull(
            "-q".takeIf { query != null },
            "--tag".takeIf { tags.isNotEmpty() },
            "--any-tag".takeIf { anyTags.isNotEmpty() },
            "--not-tag".takeIf { notTags.isNotEmpty() },
            "--untagged".takeIf { untagged },
            "--inbox".takeIf { inbox },
            "--reviewed".takeIf { reviewed },
            "--unreviewed".takeIf { unreviewed },
            "--field".takeIf { equal.isNotEmpty() },
            "--from".takeIf { from.isNotEmpty() },
            "--to".takeIf { to.isNotEmpty() },
            "--missing-field".takeIf { missingFields.isNotEmpty() },
            "--folder".takeIf { folder != null },
            "--view".takeIf { view != null },
            "--sort".takeIf { sort != null },
            "--asc".takeIf { ascending },
            "--desc".takeIf { descending },
        )

    private fun countLine(
        shown: Int,
        total: Int,
    ): String =
        when {
            offset == 0 && shown == total -> documents(total)
            shown == 0 -> "None of $total documents past --offset $offset"
            else -> "${offset + 1} to ${offset + shown} of $total documents (--limit, --offset)"
        }

    private suspend fun matching(library: LibraryReads): List<DocListItem> {
        val saved =
            view?.let { name ->
                val views = library.savedViews()
                views.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    ?: throw CliFailure(
                        Exit.USAGE,
                        "No saved view \"$name\". Views: ${views.joinToString(", ") { it.name }}.",
                    )
            }
        val defs = library.fields()
        val queue = if (inbox) library.reviewMode().reviewQueueFilter() else LibraryFilter()
        val base = saved?.filter ?: LibraryFilter()
        val filter =
            withFields(base, defs).copy(
                query = query ?: base.query,
                tagsAll = base.tagsAll + tags,
                tagsAny = base.tagsAny + anyTags,
                tagsNone = base.tagsNone + notTags,
                reviewed = reviewedFilter() ?: base.reviewed,
                folder = folder ?: base.folder,
                untaggedOnly = base.untaggedOnly || untagged || queue.untaggedOnly,
                unreviewedOrUntagged = base.unreviewedOrUntagged || queue.unreviewedOrUntagged,
            )
        val order = sortOrder(saved?.sort, defs)
        val sorted = sort != null || ascending || descending || saved != null
        if (filter.query.isNullOrBlank() || !sorted) return library.documents(filter, order)
        // A search lists best match first, whatever the sort; a sort asked for orders its matches.
        val matched = library.documents(filter, order).map { it.doc.docId }
        if (matched.isEmpty()) return emptyList()
        return library.documents(filter.copy(query = null, docIds = matched), order)
    }

    private fun reviewedFilter(): Boolean? =
        when {
            reviewed -> true
            unreviewed -> false
            else -> null
        }

    /** [base] with the field options added: their keys as the registry spells them, their values canonical. */
    private fun withFields(
        base: LibraryFilter,
        defs: List<FieldDef>,
    ): LibraryFilter {
        val equals = bounds("--field", equal, defs)
        val lower = bounds("--from", from, defs)
        val upper = bounds("--to", to, defs)
        val ranged =
            (lower.keys + upper.keys).fold(base) { filter, key ->
                filter.withFieldBounds(
                    key,
                    lower[key] ?: filter.fieldRanges[key]?.from,
                    upper[key] ?: filter.fieldRanges[key]?.to,
                )
            }
        return ranged.copy(
            fieldEquals = ranged.fieldEquals + equals,
            missingFields = ranged.missingFields + missingFields.map { fieldNamed(it, defs).key },
        )
    }

    /** [assignments] of [option] as canonical values by key; an empty value is no value, a usage error. */
    private fun bounds(
        option: String,
        assignments: List<String>,
        defs: List<FieldDef>,
    ): Map<String, String> =
        fieldEdits(assignments, defs).mapValues { (key, value) ->
            value ?: throw CliFailure(Exit.USAGE, "$option $key= has no value.")
        }

    private fun sortOrder(
        saved: LibrarySort?,
        defs: List<FieldDef>,
    ): LibrarySort {
        val field =
            when (val name = sort) {
                null -> saved?.field ?: SortField.Created
                "name" -> SortField.Name
                "created" -> SortField.Created
                "size" -> SortField.Size
                else -> SortField.Field(fieldNamed(name.removePrefix("field:"), defs).key)
            }
        val up =
            when {
                ascending -> true
                descending -> false
                sort == null && saved != null -> saved.ascending
                else -> field == SortField.Name
            }
        return LibrarySort(field, up)
    }

    private companion object {
        const val DEFAULT_LIMIT = 100
    }
}

/** `search`: full-text search, best match first, each with the words around the match. */
internal class SearchCommand :
    ReadCommand(
        "search",
        "Search document text, file names and metadata; best match first.",
        listOf(Example("search \"dental insurance\" --json", "The best matches, each with a snippet.")),
    ) {
    private val words by argument("query", help = "What to search for.").multiple(required = true)
    private val limit by option(
        "--limit",
        help = "At most this many (default $DEFAULT_LIMIT; 0 for all).",
    ).int().default(DEFAULT_LIMIT)

    override suspend fun read(library: LibraryReads) {
        if (limit < 0) throw CliFailure(Exit.USAGE, "--limit takes 0 or more.")
        val query = words.joinToString(" ")
        val result =
            if (limit == 0) {
                // Every match, ranked as the search ranks them: the list's search, counted whole.
                val all = library.documents(LibraryFilter(query = query), LibrarySort()).map { it.toJson(library.root) }
                DocumentsJson(documents = all, total = all.size, truncated = false)
            } else {
                // One more than asked for says whether there are more, without reading every match.
                val found = library.search(query, limit + 1).map { it.toJson(library.root) }
                val truncated = found.size > limit
                DocumentsJson(
                    documents = found.take(limit),
                    total = found.size.takeUnless { truncated },
                    truncated = truncated,
                )
            }
        emit(DocumentsJson.serializer(), result) { listed ->
            listed.documents.forEach { document ->
                println(document.line())
                document.snippet?.let { println("    " + it.replace('\n', ' ').trim()) }
            }
            println(
                listed.total?.let(::documents)
                    ?: "The best ${listed.documents.size}; more match (--limit 0 for all)",
            )
        }
    }

    private companion object {
        const val DEFAULT_LIMIT = 20
    }
}

/** `show`: everything the library holds about one document. */
internal class ShowCommand :
    ReadCommand(
        "show",
        "Show one document: fields, tags, file, and optionally its text and history.",
        listOf(
            Example("show 7f3a9c12 --json", "A document's metadata."),
            Example("show 7f3a9c12 --text --history", "With its text and what changed when."),
        ),
    ) {
    private val ref by argument("doc", help = DOC_HELP)
    private val withText by option("--text", help = "Include the document's OCR or embedded text.").flag()
    private val withHistory by option("--history", help = "Include the document's history.").flag()

    override suspend fun read(library: LibraryReads) {
        val item = library.resolveSingle(listOf(ref), cli.io, oneDocument(commandName))
        val id = item.doc.docId
        val shown =
            ShowJson(
                document = item.toJson(library.root),
                text = if (withText) library.text(id) else null,
                history = if (withHistory) library.history(id).map { it.toJson() } else null,
            )
        val labels = library.fields().associate { it.key to it.label }
        emit(ShowJson.serializer(), shown) { printDocument(it, labels) }
    }

    private fun java.io.PrintStream.printDocument(
        shown: ShowJson,
        labels: Map<String, String>,
    ) {
        val document = shown.document
        println(document.title)
        row("id", document.id)
        row("file", document.absolutePath ?: stateOf(document))
        row("size", "${document.size} bytes" + document.pages?.let { ", $it pages" }.orEmpty())
        row("created", document.created)
        row("reviewed", if (document.reviewed) "yes" else "no")
        row("tags", document.tags.joinToString(", ").ifEmpty { "(none)" })
        row("ocr", document.ocr)
        document.fields.forEach { (key, value) -> row(labels[key]?.let { "$key ($it)" } ?: key, value) }
        shown.history?.let { history ->
            println("History")
            history.forEach { println("  ${it.time}  ${it.change}") }
        }
        if (withText) {
            println("Text")
            println(shown.text ?: "(none yet: the app reads it while it runs, or the next time it starts)")
        }
    }

    private fun stateOf(document: DocumentJson): String = if (document.trashed) "(in the trash)" else "(file missing)"

    private fun java.io.PrintStream.row(
        name: String,
        value: String,
    ) = println("  $name: $value")
}

/** `text`: one document's text, and nothing else, on stdout. */
internal class TextCommand :
    ReadCommand(
        "text",
        "Print a document's OCR or embedded text.",
        listOf(Example("text 7f3a9c12", "The text, to read or pipe on.")),
    ) {
    private val ref by argument("doc", help = DOC_HELP)

    override suspend fun read(library: LibraryReads) {
        val id = library.resolveSingle(listOf(ref), cli.io, oneDocument(commandName)).doc.docId
        val text = library.text(id) ?: throw CliFailure(Exit.FAILED, NO_TEXT_YET)
        if (json) emit(ShowTextJson.serializer(), ShowTextJson(id = id, text = text)) {} else cli.io.out.println(text)
    }
}

/** `path`: where documents' files are, for handing to another program. */
internal class PathCommand :
    ReadCommand(
        "path",
        "Print the absolute path of each document's file.",
        listOf(Example("path 7f3a9c12", "The file, e.g. to open it in a viewer.")),
    ) {
    private val refs by argument("doc", help = DOC_HELP).multiple(required = true)

    override suspend fun read(library: LibraryReads) {
        val found = library.resolveEach(refs, cli.io)
        val paths =
            found.documents.map { item ->
                val path = item.toJson(library.root).absolutePath
                PathJson(item.doc.docId, path, reason = if (path == null) NO_FILE else null)
            } + found.unresolved.map { PathJson(it.ref, null, reason = it.why) }
        emit(PathsJson.serializer(), PathsJson(paths = paths)) { all ->
            all.paths.forEach { each ->
                if (each.path != null) {
                    println(each.path)
                } else {
                    val named = if (each.id.length > SHORT_ID) each.id.take(SHORT_ID) else each.id
                    cli.io.err.println("$named: ${each.reason}")
                }
            }
        }
        val missing = paths.count { it.path == null }
        val failure =
            when (missing) {
                0 -> null
                paths.size -> CliFailure(Exit.FAILED, "No document given has a file in the library now.")
                else -> CliFailure(Exit.PARTIAL, "$missing of ${paths.size} have no file in the library now.")
            }
        failure?.let { throw it }
    }
}

private const val NO_FILE = "has no file in the library now"

/** `export`: copies of documents outside the library. The library's files are only read. */
internal class ExportCommand :
    ReadCommand(
        "export",
        "Copy documents out of the library; the library is not changed.",
        listOf(
            Example("export 7f3a9c12 --dir ~/Desktop", "A copy, under the document's file name."),
            Example("export 7f3a9c12 --baked -o - > copy.pdf", "A copy with its metadata embedded, on stdout."),
        ),
    ) {
    private val refs by argument("doc", help = DOC_HELP).multiple(required = true)
    private val directory by option(
        "--dir",
        metavar = "dir",
        help = "Write each copy into this folder, under its file name.",
    )
    private val output by option(
        "-o",
        "--output",
        metavar = "file",
        help = "Write one document to this file; \"-\" is stdout.",
    )
    private val baked by option("--baked", help = "Embed the metadata in the copy (XMP).").flag()

    override suspend fun read(library: LibraryReads) {
        val misuse =
            when {
                directory != null && output != null -> "Give --dir <dir> or -o <file>, not both."
                output == STDIN && json -> "--json does not go with -o -: stdout holds the PDF."
                else -> null
            }
        misuse?.let { throw CliFailure(Exit.USAGE, it) }
        when (val single = output) {
            null -> {
                val found = library.resolveEach(refs, cli.io)
                report(toFolder(library, found.documents) + found.unresolvedResults())
            }

            STDIN -> {
                toStdout(library, one(library))
            }

            else -> {
                val item = one(library)
                report(listOf(copied(library, item, outside(library, cli.io.cwd.resolve(single)))))
            }
        }
    }

    private suspend fun one(library: LibraryReads): DocListItem =
        library.resolveSingle(refs, cli.io, "-o takes one document; use --dir <dir> for several.")

    /** Every copy that can be made, each failure (a name taken, an unreadable file) its own item's result. */
    private suspend fun toFolder(
        library: LibraryReads,
        items: List<DocListItem>,
    ): List<ResultJson> {
        val dir =
            directory?.let { cli.io.cwd.resolve(it) }?.takeIf { Files.isDirectory(it) }
                ?: throw CliFailure(Exit.USAGE, "Give --dir <dir> with a folder that exists, or -o <file>.")
        outside(library, dir)
        return items.map { item -> copied(library, item, dir.resolve(item.doc.fileName)) }
    }

    private fun report(results: List<ResultJson>) {
        printResults(results, dryRun = false)
        failureOf(results)?.let { throw it }
    }

    /**
     * [target], refused when it is the library folder or lies in it, by whatever way it is reached: a
     * relative path, `..`, a link, a bind mount, or another case on a filesystem that ignores case. A
     * copy there would be a new file in the library, which the next scan takes in as a document. Each
     * folder the path passes through that exists is compared with the library folder as a file, so
     * the filesystem itself says whether they are one.
     */
    private fun outside(
        library: LibraryReads,
        target: Path,
    ): Path {
        val absolute = target.toAbsolutePath()
        val through = generateSequence(absolute) { it.parent } + generateSequence(absolute.normalize()) { it.parent }
        if (through.any { isSameFile(it, library.root) }) {
            throw CliFailure(
                Exit.USAGE,
                "$target is inside the library folder; export copies documents out of the library.",
            )
        }
        return target
    }

    private fun isSameFile(
        a: Path,
        b: Path,
    ): Boolean =
        try {
            Files.exists(a) && Files.isSameFile(a, b)
        } catch (_: IOException) {
            false
        }

    /** [item] copied to [target] as its result: done with where the copy is, or failed with why not. */
    private suspend fun copied(
        library: LibraryReads,
        item: DocListItem,
        target: Path,
    ): ResultJson =
        try {
            toFile(library, item, target)
            item.result(ResultJson.DONE, target.toString())
        } catch (e: CliFailure) {
            item.result(ResultJson.FAILED, e.message)
        }

    private suspend fun toFile(
        library: LibraryReads,
        item: DocListItem,
        target: Path,
    ) {
        val stream =
            try {
                Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            } catch (e: IOException) {
                throw CliFailure(
                    Exit.FAILED,
                    "Cannot write $target: it exists already, or its folder cannot be written (${e.message}).",
                    e,
                )
            }
        // A copy that did not finish (unreadable, a full disk, the command stopped) is not left behind.
        var whole = false
        try {
            stream.use { copy(library, item, it) }
            whole = true
        } catch (e: IOException) {
            throw CliFailure(Exit.FAILED, "Cannot write $target: ${e.message}", e)
        } finally {
            if (!whole) deletePartial(target)
        }
    }

    /**
     * [item] on stdout, once it is known to be whole: its bytes go to a temporary file first, and only
     * bytes found to be the document's own reach stdout, which a reader cannot take back.
     */
    private suspend fun toStdout(
        library: LibraryReads,
        item: DocListItem,
    ) {
        if (baked) {
            cli.io.out.write(library.bakedCopy(item.doc.docId) ?: throw unreadable(item))
            cli.io.out.flush()
            return
        }
        val temp = Files.createTempFile("npn-export-", ".pdf")
        try {
            Files.newOutputStream(temp).use { copy(library, item, it) }
            Files.copy(temp, cli.io.out)
            cli.io.out.flush()
        } catch (e: IOException) {
            throw CliFailure(Exit.FAILED, "${item.doc.docId.take(SHORT_ID)} could not be copied: ${e.message}", e)
        } finally {
            deletePartial(temp)
        }
    }

    private fun deletePartial(target: Path) {
        try {
            Files.deleteIfExists(target)
        } catch (e: IOException) {
            cli.io.err.println("A partial copy is left at $target: ${e.message}")
        }
    }

    private fun unreadable(item: DocListItem) =
        CliFailure(Exit.FAILED, "${item.doc.docId.take(SHORT_ID)} could not be read from the library.")

    private suspend fun copy(
        library: LibraryReads,
        item: DocListItem,
        sink: java.io.OutputStream,
    ) {
        val id = item.doc.docId
        if (baked) {
            sink.write(library.bakedCopy(id) ?: throw unreadable(item))
        } else if (!library.streamDocument(id) { bytes, length -> sink.write(bytes, 0, length) }) {
            throw unreadable(item)
        }
        sink.flush()
    }
}

/** `tags`: the library's tags and how many documents carry each. */
internal class TagsCommand :
    ReadCommand(
        "tags",
        "List the library's tags with their document counts.",
        listOf(Example("tags --json", "The tag vocabulary.")),
    ) {
    override suspend fun read(library: LibraryReads) {
        emit(TagsJson.serializer(), TagsJson(tags = library.tags().map { it.toJson() })) { all ->
            all.tags.forEach { println("${it.count.toString().padStart(COUNT_WIDTH)}  ${it.name}") }
        }
    }

    private companion object {
        const val COUNT_WIDTH = 6
    }
}

/** `fields`: the library's field definitions, or the values one field has across the library. */
internal class FieldsCommand :
    ReadCommand(
        "fields",
        "List the library's fields (key, type, label), or one field's values.",
        listOf(
            Example("fields --json", "The fields a document can have, with their types."),
            Example("fields --values correspondent", "The values in use for one field."),
        ),
    ) {
    private val valuesOf by option("--values", metavar = "key", help = "List the values this field has, instead.")
    private val limit by option(
        "--limit",
        help = "At most this many values (default $DEFAULT_LIMIT; 0 for all).",
    ).int().default(DEFAULT_LIMIT)

    override suspend fun read(library: LibraryReads) {
        if (limit < 0) throw CliFailure(Exit.USAGE, "--limit takes 0 or more.")
        val defs = library.fields()
        val key = valuesOf?.let { fieldNamed(it, defs).key }
        if (key != null) {
            val most = if (limit == 0) Int.MAX_VALUE else limit
            val values = ValuesJson(key = key, values = library.fieldValues(key, most))
            emit(ValuesJson.serializer(), values) { all -> all.values.forEach { println(it) } }
        } else {
            emit(FieldsJson.serializer(), FieldsJson(fields = defs.map { it.toJson() })) { all ->
                all.fields.forEach { println("${it.key}  ${it.type}  ${it.label}") }
            }
        }
    }

    private companion object {
        const val DEFAULT_LIMIT = 200
    }
}

/** `views`: the library's saved views, each a named filter and sort `list --view` starts from. */
internal class ViewsCommand :
    ReadCommand(
        "views",
        "List the library's saved views.",
        listOf(Example("views --json", "Saved views with their filters, as list's options name them.")),
    ) {
    override suspend fun read(library: LibraryReads) {
        emit(ViewsJson.serializer(), ViewsJson(views = library.savedViews().map { it.toJson() })) { all ->
            all.views.forEach { println(it.name) }
        }
    }
}

/** "1 document", "3 documents". */
internal fun documents(count: Int): String = if (count == 1) "1 document" else "$count documents"
