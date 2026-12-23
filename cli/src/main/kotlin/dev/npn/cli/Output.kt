package dev.npn.cli

import dev.npn.core.app.DocListItem
import dev.npn.core.app.SavedView
import dev.npn.core.app.TagInfo
import dev.npn.core.db.FtsQuery
import dev.npn.core.history.DocumentHistoryRecord
import dev.npn.core.history.HistoryEntry
import dev.npn.core.history.HistoryOrigin
import dev.npn.core.index.WriteBlock
import dev.npn.core.model.FieldDef
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.OcrState
import dev.npn.core.model.SortField
import dev.npn.core.settings.CliAccess
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.nio.file.Path
import java.time.Instant

// What `--json` prints. These types are the command line's wire format and belong to it: core's
// read types can change without changing what a script parses. SCHEMA rises with a breaking change.

internal const val SCHEMA = 1

/** How many hex digits of a document id the human output shows; enough to name it again. */
internal const val SHORT_ID = 12

@Serializable
internal data class DocumentJson(
    val id: String,
    val title: String,
    val fileName: String,
    /** Relative to the library folder; null for a document with no file there now. */
    val path: String?,
    val absolutePath: String?,
    val size: Long,
    val pages: Int?,
    val created: String,
    val reviewed: Boolean,
    val tags: List<String>,
    /** Field values by key, in canonical form (`yyyy-MM-dd`, plain numbers). */
    val fields: Map<String, String>,
    val trashed: Boolean,
    val missing: Boolean,
    val ocr: String,
    val snippet: String? = null,
)

@Serializable
internal data class DocumentsJson(
    val schema: Int = SCHEMA,
    val documents: List<DocumentJson>,
    /**
     * How many documents matched; more than [documents] holds when the limit or the offset cut the
     * list. Null where it was not counted: a `search` the limit cut short.
     */
    val total: Int?,
    /** Whether more documents match than [documents] holds, after it. */
    val truncated: Boolean,
)

@Serializable
internal data class HistoryJson(
    val time: String,
    val origin: String,
    val change: String,
)

@Serializable
internal data class ShowJson(
    val schema: Int = SCHEMA,
    val document: DocumentJson,
    /** With `--text`: the document's text, null while it has none yet. */
    val text: String? = null,
    val history: List<HistoryJson>? = null,
)

@Serializable
internal data class ShowTextJson(
    val schema: Int = SCHEMA,
    val id: String,
    val text: String,
)

@Serializable
internal data class TagJson(
    val name: String,
    val count: Int,
    val color: String?,
)

@Serializable
internal data class TagsJson(
    val schema: Int = SCHEMA,
    val tags: List<TagJson>,
)

@Serializable
internal data class FieldJson(
    val key: String,
    val label: String,
    val type: String,
    val showByDefault: Boolean,
    val aiEnabled: Boolean,
    val perDocument: Boolean,
    val hint: String?,
)

@Serializable
internal data class FieldsJson(
    val schema: Int = SCHEMA,
    val fields: List<FieldJson>,
)

@Serializable
internal data class ValuesJson(
    val schema: Int = SCHEMA,
    val key: String,
    val values: List<String>,
)

/** A saved view's filter, each part named as the `list` option that sets it. */
@Serializable
internal data class ViewFilterJson(
    /** The view lists only these documents (no `list` option sets this); empty for no such limit. */
    val ids: List<String>,
    /** `-q`: full-text search. */
    val query: String?,
    /** `--tag`: has all of these. */
    val tag: List<String>,
    /** `--any-tag`: has at least one of these. */
    val anyTag: List<String>,
    /** `--not-tag`: has none of these. */
    val notTag: List<String>,
    /** `--untagged`. */
    val untagged: Boolean,
    /** `--reviewed` (true), `--unreviewed` (false), or either (null). */
    val reviewed: Boolean?,
    /** Not reviewed, or untagged: what `--inbox` lists in the inbox workflow. */
    val unreviewedOrUntagged: Boolean,
    /** `--field key=value`, canonical. */
    val field: Map<String, String>,
    /** `--from key=value`, canonical. */
    val from: Map<String, String>,
    /** `--to key=value`, canonical. */
    val to: Map<String, String>,
    /** `--missing-field`: lacks at least one of these. */
    val missingField: List<String>,
    /** `--folder`. */
    val folder: String?,
)

@Serializable
internal data class ViewJson(
    val name: String,
    val pinned: Boolean,
    val filter: ViewFilterJson,
    /** As `list --sort` takes it: `name`, `created`, `size` or `field:<key>`. */
    val sort: String,
    /** `--asc` (true) or `--desc` (false). */
    val ascending: Boolean,
)

@Serializable
internal data class ViewsJson(
    val schema: Int = SCHEMA,
    val views: List<ViewJson>,
)

@Serializable
internal data class PathJson(
    /** The document's id; where no document was found, the id or prefix as given. */
    val id: String,
    /** The file's absolute path; null for a document with no file in the library now, or none found. */
    val path: String?,
    /** Why [path] is null: the document has no file now, or no document has the id given. */
    val reason: String? = null,
)

@Serializable
internal data class PathsJson(
    val schema: Int = SCHEMA,
    val paths: List<PathJson>,
)

@Serializable
internal data class StatusJson(
    val schema: Int = SCHEMA,
    val version: String,
    /** `OFF`, `READ_ONLY` or `READ_WRITE`. */
    val access: String,
    /**
     * Which process ran the command: `APP` (the open app), `HEADLESS` (the app in the background,
     * started by a command) or `COMMAND` (the command's own process, which opens no library: access
     * is off, or none is set up).
     */
    val host: String,
    val library: String? = null,
    /** Why the library refuses writes now; null while it takes them. */
    val writeBlock: String? = null,
    val documents: Int? = null,
    val trashed: Int? = null,
    val missing: Int? = null,
    val tags: Int? = null,
    val ocrPending: Int? = null,
    /** Why the library did not open; null when it did, or access is off. */
    val libraryError: String? = null,
)

/** One item of a write command: what was asked of it and what became of it. */
@Serializable
internal data class ResultJson(
    /** The document's id, the file an import was given, or an id no document was found for, as given. */
    val item: String,
    /** A stable word for the outcome: `done`, `would`, `unchanged`, `duplicate`, `failed`, ... */
    val outcome: String,
    val detail: String? = null,
    /** The document the item is now, where the command made or found one. */
    val id: String? = null,
    /**
     * Why the library refused this item's change, or refused one before it so it was not tried: what
     * makes the command's exit code [Exit.WRITE_BLOCKED]. Not on the wire: `detail` says it there.
     */
    @Transient val refusedBy: WriteBlock? = null,
) {
    val failed: Boolean get() = outcome == FAILED

    companion object {
        const val DONE = "done"
        const val WOULD = "would"
        const val UNCHANGED = "unchanged"
        const val DUPLICATE = "duplicate"
        const val FAILED = "failed"
    }
}

@Serializable
internal data class ResultsJson(
    val schema: Int = SCHEMA,
    val dryRun: Boolean,
    val results: List<ResultJson>,
)

@Serializable
internal data class ErrorBody(
    val code: String,
    val message: String,
)

@Serializable
internal data class ErrorJson(
    val schema: Int = SCHEMA,
    val error: ErrorBody,
)

@Serializable
internal data class VersionJson(
    val schema: Int = SCHEMA,
    val version: String,
)

@Serializable
internal data class SkillJson(
    val schema: Int = SCHEMA,
    /** The skill's SKILL.md, as `skill` prints it without `--json`. */
    val skill: String,
)

/**
 * [text] as a terminal may be shown it: every control character but a newline and a tab (an escape
 * sequence's ESC, a bell, a carriage return that writes over the line) as a visible `\x1b`, so a
 * title, a tag or a document's text cannot move the cursor, recolour or retitle the terminal, or
 * hide what was printed before it. A CRLF line end is a newline. Text output only: JSON escapes
 * them itself, and `export` writes a file's own bytes.
 */
internal fun terminalSafe(text: String): String {
    if (text.none(::shownEscaped)) return text
    return buildString(text.length + ESCAPE_ROOM) {
        text.replace("\r\n", "\n").forEach { c ->
            if (shownEscaped(c)) append("\\x").append(c.code.toString(HEX).padStart(2, '0')) else append(c)
        }
    }
}

private fun shownEscaped(c: Char): Boolean = c.isISOControl() && c != '\n' && c != '\t'

private const val ESCAPE_ROOM = 16
private const val HEX = 16

// Each enum a JSON value names, spelled here once: a constant renamed in core (or here) must not
// change what a script parses. Schema 1's words are the constants' names when it shipped.

internal val OcrState.wire: String
    get() =
        when (this) {
            OcrState.NONE -> "NONE"
            OcrState.PENDING -> "PENDING"
            OcrState.DONE -> "DONE"
            OcrState.FAILED -> "FAILED"
            OcrState.ADOPTED -> "ADOPTED"
        }

internal val HistoryOrigin.wire: String
    get() =
        when (this) {
            HistoryOrigin.THIS_DEVICE -> "THIS_DEVICE"
            HistoryOrigin.ANOTHER_DEVICE -> "ANOTHER_DEVICE"
            HistoryOrigin.UNKNOWN -> "UNKNOWN"
        }

internal val WriteBlock.wire: String
    get() =
        when (this) {
            WriteBlock.NEWER_FORMAT -> "NEWER_FORMAT"
            WriteBlock.JOURNAL_DAMAGED -> "JOURNAL_DAMAGED"
            WriteBlock.RECONCILE_FAILED -> "RECONCILE_FAILED"
        }

internal val CliAccess.wire: String
    get() =
        when (this) {
            CliAccess.OFF -> "OFF"
            CliAccess.READ_ONLY -> "READ_ONLY"
            CliAccess.READ_WRITE -> "READ_WRITE"
        }

internal val Host.wire: String
    get() =
        when (this) {
            Host.APP -> "APP"
            Host.HEADLESS -> "HEADLESS"
            Host.COMMAND -> "COMMAND"
        }

/** An error's `code`. */
internal val Exit.wire: String
    get() =
        when (this) {
            Exit.OK -> "OK"
            Exit.FAILED -> "FAILED"
            Exit.USAGE -> "USAGE"
            Exit.DISABLED -> "DISABLED"
            Exit.NEEDS_WRITE -> "NEEDS_WRITE"
            Exit.NO_LIBRARY -> "NO_LIBRARY"
            Exit.NO_DOCUMENT -> "NO_DOCUMENT"
            Exit.PARTIAL -> "PARTIAL"
            Exit.WRITE_BLOCKED -> "WRITE_BLOCKED"
            Exit.APP_RUNNING -> "APP_RUNNING"
            Exit.BUSY -> "BUSY"
            Exit.NEEDS_YES -> "NEEDS_YES"
            Exit.BROKEN_PIPE -> "BROKEN_PIPE"
        }

internal fun isoTime(millis: Long): String = Instant.ofEpochMilli(millis).toString()

internal fun DocListItem.toJson(root: Path): DocumentJson {
    // A trashed or missing document's row waits at a sentinel path with no file behind it.
    val path = doc.relPath.takeUnless { doc.trashed || doc.missing || doc.deleted }
    return DocumentJson(
        id = doc.docId,
        title = doc.displayTitle,
        fileName = doc.fileName,
        path = path,
        absolutePath = path?.let { root.resolve(it).toString() },
        size = doc.size,
        pages = doc.pageCount,
        created = isoTime(doc.createdAt),
        reviewed = doc.reviewed,
        tags = tags,
        // By key, as the app lists them: the index reads them in no particular order.
        fields =
            doc.fields.entries
                .sortedWith(
                    compareBy(String.CASE_INSENSITIVE_ORDER) { it.key },
                ).associate { it.toPair() },
        trashed = doc.trashed,
        missing = doc.missing,
        ocr = doc.ocrState.wire,
        snippet = snippet?.let(FtsQuery::plainSnippet),
    )
}

/** One line for a list: short id, the document's date (or the day it was created), title, tags. */
internal fun DocumentJson.line(): String {
    val day = fields[FieldKeys.DOC_DATE] ?: created.take(ISO_DAY)
    val tagged = if (tags.isEmpty()) "" else "  [" + tags.joinToString(", ") + "]"
    return "${id.take(SHORT_ID)}  $day  $title$tagged"
}

private const val ISO_DAY = 10

internal fun TagInfo.toJson() = TagJson(name, count, color)

internal fun FieldDef.toJson() =
    FieldJson(
        key = key,
        label = label,
        type = type.wire,
        showByDefault = showByDefault,
        aiEnabled = aiEnabled,
        perDocument = perDocument,
        hint = hint,
    )

internal fun SavedView.toJson() =
    ViewJson(
        name = name,
        pinned = pinned,
        filter =
            ViewFilterJson(
                ids = filter.docIds,
                query = filter.query?.takeIf { it.isNotBlank() },
                tag = filter.tagsAll,
                anyTag = filter.tagsAny,
                notTag = filter.tagsNone,
                untagged = filter.untaggedOnly,
                reviewed = filter.reviewed,
                unreviewedOrUntagged = filter.unreviewedOrUntagged,
                field = filter.fieldEquals,
                from = filter.fieldRanges.mapNotNull { (key, range) -> range.from?.let { key to it } }.toMap(),
                to = filter.fieldRanges.mapNotNull { (key, range) -> range.to?.let { key to it } }.toMap(),
                missingField = filter.missingFields,
                folder = filter.folder,
            ),
        sort = sort.field.listName(),
        ascending = sort.ascending,
    )

/** The sorts `list --sort` names by a word ([listName]); a field's is `field:<key>`. */
internal val NAMED_SORTS = listOf(SortField.Name, SortField.Created, SortField.Size)

/** [SortField] as `list --sort` names it: core calls the creation sort `added` on its own wire. */
internal fun SortField.listName(): String =
    when (this) {
        SortField.Name -> "name"
        SortField.Created -> "created"
        SortField.Size -> "size"
        is SortField.Field -> "field:$key"
    }

internal fun DocumentHistoryRecord.toJson() = HistoryJson(isoTime(timeMillis), origin.wire, entry.describe())

/** A history change in a few English words. A change this build cannot name is given by its operation. */
private fun HistoryEntry.describe(): String =
    when (this) {
        is HistoryEntry.TagAdded -> "tag added: $tag"
        is HistoryEntry.TagRemoved -> "tag removed: $tag"
        is HistoryEntry.Reviewed -> if (reviewed == true) "marked reviewed" else "marked unreviewed"
        is HistoryEntry.ReviewUnreadable -> "review marker: $value"
        is HistoryEntry.OcrEnginePinned -> "OCR engine: ${engine ?: "automatic"}"
        is HistoryEntry.StoragePathSet -> "moved to: ${path ?: "(no path)"}"
        is HistoryEntry.FieldSet -> if (value == null) "field cleared: $key" else "field set: $key = $value"
        is HistoryEntry.Trashed -> "moved to the trash from: $path"
        HistoryEntry.Restored -> "restored"
        HistoryEntry.Deleted -> "deleted for good"
        is HistoryEntry.Relinked -> "replaced by document ${newDocId.take(SHORT_ID)}"
        is HistoryEntry.TagRenamed -> "tag renamed: $from to $to"
        is HistoryEntry.TagMerged -> "tag merged: $from into $to"
        is HistoryEntry.TagStyled -> "tag restyled: $tag"
        is HistoryEntry.SettingChanged -> "setting changed: $key"
        is HistoryEntry.Unknown -> "unknown change: $operation"
        is HistoryEntry.Undecodable -> "unreadable change: $operation"
    }
