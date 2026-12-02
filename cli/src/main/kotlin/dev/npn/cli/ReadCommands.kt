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

private const val DOC_HELP = "A document id, or its first 8 or more hex digits. \"-\" reads ids from stdin."

/** `list`: the documents a filter matches. Its options are `LibraryFilter`, so it means what the app's filter means. */
internal class ListCommand :
    ReadCommand(
        "list",
        "List documents, newest first, optionally filtered.",
        listOf(
            Example("list --json", "Every document (the first 100)."),
            Example("list --untagged --ids", "The ids of the documents with no tag."),
            Example("list --tag invoice --from docDate=2026-01-01 --to docDate=2026-03-31", "Invoices of a quarter."),
            Example("list -q \"water bill\" --sort name --limit 20", "Full-text search, by name."),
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
    private val trashed by option("--trashed", help = "List the trash instead; the filters do not apply.").flag()
    private val sort by option("--sort", help = "name, created, size, or field:<key>.")
    private val ascending by option("--asc", help = "Smallest or earliest first.").flag()
    private val descending by option("--desc", help = "Largest or latest first.").flag()
    private val limit by option("--limit", help = "At most this many (default $DEFAULT_LIMIT; 0 for all).")
        .int()
        .default(DEFAULT_LIMIT)
    private val ids by option("--ids", help = "Print only the ids, one per line.").flag()

    override suspend fun read(library: LibraryReads) {
        val all = if (trashed) library.trashed() else matching(library)
        val shown = if (limit > 0) all.take(limit) else all
        val result =
            DocumentsJson(
                documents = shown.map { it.toJson(library.root) },
                total = all.size,
                truncated =
                    shown.size < all.size,
            )
        emit(DocumentsJson.serializer(), result) { listed ->
            listed.documents.forEach { println(if (ids) it.id else it.line()) }
            if (!ids) {
                val shownCount = listed.documents.size
                val total = listed.total
                println(if (listed.truncated) "$shownCount of $total documents (--limit)" else "$total documents")
            }
        }
        if (ids && result.truncated) {
            cli.io.err.println("Only the first ${shown.size} of ${all.size}; pass --limit 0 for all.")
        }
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
        return library.documents(filter, sortOrder(saved?.sort, defs))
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
        val equals =
            fieldEdits(equal, defs).mapValues { (key, value) ->
                value
                    ?: throw CliFailure(Exit.USAGE, "--field $key= has no value.")
            }
        val lower = fieldEdits(from, defs)
        val upper = fieldEdits(to, defs)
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
        help = "At most this many (default $DEFAULT_LIMIT).",
    ).int().default(DEFAULT_LIMIT)

    override suspend fun read(library: LibraryReads) {
        val found = library.search(words.joinToString(" "), limit.coerceAtLeast(1)).map { it.toJson(library.root) }
        emit(
            DocumentsJson.serializer(),
            DocumentsJson(documents = found, total = found.size, truncated = false),
        ) { result ->
            result.documents.forEach { document ->
                println(document.line())
                document.snippet?.let { println("    " + it.replace('\n', ' ').trim()) }
            }
            println("${result.total} documents")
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
        val item = library.resolve(listOf(ref), cli.io).single()
        val id = item.doc.docId
        val shown =
            ShowJson(
                document = item.toJson(library.root),
                text = if (withText) library.text(id).orEmpty() else null,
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
        shown.text?.let {
            println("Text")
            println(it)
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
        val id =
            library
                .resolve(listOf(ref), cli.io)
                .single()
                .doc.docId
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
        val paths =
            library.resolve(refs, cli.io).map { item ->
                item.toJson(library.root).absolutePath
                    ?: throw CliFailure(Exit.FAILED, "${item.doc.docId.take(SHORT_ID)} has no file in the library now.")
            }
        emit(PathsJson.serializer(), PathsJson(paths = paths)) { all -> all.paths.forEach { println(it) } }
    }
}

/** `export`: copies of documents outside the library. The library's files are only read. */
internal class ExportCommand :
    ReadCommand(
        "export",
        "Copy documents out of the library; the library is not changed.",
        listOf(
            Example("export 7f3a9c12 --to ~/Desktop", "A copy, under the document's file name."),
            Example("export 7f3a9c12 --baked -o - > copy.pdf", "A copy with its metadata embedded, on stdout."),
        ),
    ) {
    private val refs by argument("doc", help = DOC_HELP).multiple(required = true)
    private val directory by option(
        "--to",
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
        val items = library.resolve(refs, cli.io)
        when (val single = output) {
            null -> toFolder(library, items)
            STDIN -> copy(library, one(items), cli.io.out)
            else -> toFile(library, one(items), outside(library, cli.io.cwd.resolve(single)))
        }
    }

    private fun one(items: List<DocListItem>): DocListItem =
        items.singleOrNull() ?: throw CliFailure(Exit.USAGE, "-o takes one document; use --to <dir> for several.")

    /**
     * Every copy that can be made, each failure (a name taken, an unreadable file) said on stderr
     * and the rest still copied; the exit code says whether some or all failed.
     */
    private suspend fun toFolder(
        library: LibraryReads,
        items: List<DocListItem>,
    ) {
        val dir =
            directory?.let { cli.io.cwd.resolve(it) }?.takeIf { Files.isDirectory(it) }
                ?: throw CliFailure(Exit.USAGE, "Give --to <dir> with a folder that exists, or -o <file>.")
        outside(library, dir)
        val failed =
            items.count { item ->
                try {
                    toFile(library, item, dir.resolve(item.doc.fileName))
                    false
                } catch (e: CliFailure) {
                    cli.io.err.println(e.message)
                    true
                }
            }
        val failure =
            when (failed) {
                0 -> null
                items.size -> CliFailure(Exit.FAILED, "Nothing was copied: $failed failed.")
                else -> CliFailure(Exit.PARTIAL, "$failed of ${items.size} were not copied.")
            }
        failure?.let { throw it }
    }

    /**
     * [target], refused when it lies inside the library folder (through a link too): a copy there
     * would be a new file in the library, which the next scan takes in as a document.
     */
    private fun outside(
        library: LibraryReads,
        target: Path,
    ): Path {
        val root = library.root.toRealPath()
        val folder = (if (Files.isDirectory(target)) target else target.parent)?.takeIf { Files.isDirectory(it) }
        if (folder != null && folder.toRealPath().startsWith(root)) {
            throw CliFailure(
                Exit.USAGE,
                "$target is inside the library folder; export copies documents out of the library.",
            )
        }
        return target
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
        if (output != STDIN) cli.io.err.println("${item.doc.docId.take(SHORT_ID)} -> $target")
    }

    private fun deletePartial(target: Path) {
        try {
            Files.deleteIfExists(target)
        } catch (e: IOException) {
            cli.io.err.println("A partial copy is left at $target: ${e.message}")
        }
    }

    private suspend fun copy(
        library: LibraryReads,
        item: DocListItem,
        sink: java.io.OutputStream,
    ) {
        val id = item.doc.docId
        val unreadable = CliFailure(Exit.FAILED, "${id.take(SHORT_ID)} could not be read from the library.")
        if (baked) {
            sink.write(library.bakedCopy(id) ?: throw unreadable)
        } else if (!library.streamDocument(id) { bytes, length -> sink.write(bytes, 0, length) }) {
            throw unreadable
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
        help = "At most this many values (default $DEFAULT_LIMIT).",
    ).int().default(DEFAULT_LIMIT)

    override suspend fun read(library: LibraryReads) {
        val defs = library.fields()
        val key = valuesOf?.let { fieldNamed(it, defs).key }
        if (key != null) {
            val values = ValuesJson(key = key, values = library.fieldValues(key, limit.coerceAtLeast(1)))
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
        listOf(Example("views --json", "Saved views with their filters.")),
    ) {
    override suspend fun read(library: LibraryReads) {
        emit(ViewsJson.serializer(), ViewsJson(views = library.savedViews().map { it.toJson() })) { all ->
            all.views.forEach { println(it.name) }
        }
    }
}
