package dev.npn.cli

import dev.npn.core.app.DocListItem
import dev.npn.core.app.ImportOutcome
import dev.npn.core.app.LibraryDiagnostics
import dev.npn.core.app.LibraryFilter
import dev.npn.core.app.RelocationOutcome
import dev.npn.core.app.SavedView
import dev.npn.core.app.TagInfo
import dev.npn.core.history.DocumentHistoryRecord
import dev.npn.core.index.ScanReport
import dev.npn.core.index.WriteBlock
import dev.npn.core.model.FieldDef
import dev.npn.core.model.LibrarySort
import dev.npn.core.model.ReviewMode
import java.nio.file.Path

/**
 * The library as a command that only reads sees it: the reading members of the session's facets and
 * nothing else. A read command is compiled against this, so one that changes the library does not
 * compile; [LibraryWrites] is the only way to a write, and only [LibraryGate.writing] hands one out.
 */
internal interface LibraryReads {
    /** The library folder, which a document's path is relative to. */
    val root: Path

    suspend fun documents(
        filter: LibraryFilter,
        sort: LibrarySort,
    ): List<DocListItem>

    /** As [documents], but in [sort]'s order where [filter] has a query too, not best match first. */
    suspend fun sortedDocuments(
        filter: LibraryFilter,
        sort: LibrarySort,
    ): List<DocListItem>

    suspend fun search(
        query: String,
        limit: Int,
    ): List<DocListItem>

    /** The document with exactly this id, in the trash or not; null when the library has none. */
    suspend fun document(docId: String): DocListItem?

    /** The live documents among [docIds], read in one pass and in no particular order. */
    suspend fun liveDocuments(docIds: List<String>): List<DocListItem>

    /**
     * The ids that start with [prefix] of the documents not deleted for good (live, in the trash, or
     * missing their file), in order, at most [limit] of them.
     */
    suspend fun docIdsWithPrefix(
        prefix: String,
        limit: Int,
    ): List<String>

    /** The documents in the trash, with their tags and fields. */
    suspend fun trashed(): List<DocListItem>

    suspend fun history(docId: String): List<DocumentHistoryRecord>

    suspend fun tags(): List<TagInfo>

    suspend fun fields(): List<FieldDef>

    suspend fun fieldValues(
        key: String,
        limit: Int,
    ): List<String>

    suspend fun savedViews(): List<SavedView>

    suspend fun reviewMode(): ReviewMode

    /** The document's OCR or embedded text; null when it has none yet. */
    suspend fun text(docId: String): String?

    /** The document's bytes as stored, into [sink]; false when they could not be read as its own. */
    suspend fun streamDocument(
        docId: String,
        sink: (ByteArray, Int) -> Unit,
    ): Boolean

    /**
     * A copy of the document with its metadata in XMP, into [sink]; false when it could not be made.
     * The library's file is not touched.
     */
    suspend fun streamBakedCopy(
        docId: String,
        sink: (ByteArray, Int) -> Unit,
    ): Boolean

    suspend fun counts(): LibraryDiagnostics

    suspend fun writeBlock(): WriteBlock?
}

/**
 * The library as a command that changes it sees it. Every member is a call on a session facet, so
 * every write goes through the journal's coordinator as a screen's does. Deliberately absent: delete
 * for good, bake in place, tag and field administration, library settings, anything that spends on AI.
 */
internal interface LibraryWrites : LibraryReads {
    suspend fun importPdf(
        source: Path,
        name: String,
    ): ImportOutcome

    suspend fun addTag(
        docIds: List<String>,
        tag: String,
    )

    suspend fun removeTag(
        docIds: List<String>,
        tag: String,
    )

    /** Tags and fields as one journal transaction; a field with a null value is cleared. */
    suspend fun applyEdits(
        docIds: List<String>,
        addTags: List<String>,
        fields: Map<String, String?>,
        fillOnly: Boolean,
    )

    suspend fun setReviewed(
        docIds: List<String>,
        reviewed: Boolean,
    )

    suspend fun rename(
        docId: String,
        newFileName: String,
    ): RelocationOutcome

    suspend fun move(
        docId: String,
        newFolder: String,
    ): RelocationOutcome

    /** False when the document was in the trash already, deleted, or unknown. */
    suspend fun trash(docId: String): Boolean

    /** Restore one document from the trash; a document not in the trash is left as it is. */
    suspend fun restore(docId: String)

    suspend fun rescan(): ScanReport
}

/**
 * Hands a command the library, by what the settings allow. The one place the mode decides: a
 * command asks for [reading] or [writing] and never checks the mode itself.
 */
internal interface LibraryGate {
    /** Fails with [Exit.DISABLED] while command-line access is off. */
    suspend fun <T> reading(block: suspend (LibraryReads) -> T): T

    /** Fails with [Exit.NEEDS_WRITE] unless the settings allow the command line to change the library. */
    suspend fun <T> writing(block: suspend (LibraryWrites) -> T): T
}
