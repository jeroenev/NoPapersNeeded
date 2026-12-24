package dev.npn.cli

import dev.npn.core.app.DocListItem
import dev.npn.core.app.ImportOutcome
import dev.npn.core.app.LibraryDiagnostics
import dev.npn.core.app.LibraryFilter
import dev.npn.core.app.LibrarySession
import dev.npn.core.app.RelocationOutcome
import dev.npn.core.app.SavedView
import dev.npn.core.app.TagInfo
import dev.npn.core.fs.ExternalSource
import dev.npn.core.history.DocumentHistoryRecord
import dev.npn.core.index.ScanReport
import dev.npn.core.index.WriteBlock
import dev.npn.core.model.FieldDef
import dev.npn.core.model.LibrarySort
import dev.npn.core.model.ReviewMode
import dev.npn.core.settings.CliAccess
import kotlinx.coroutines.flow.first
import java.nio.file.Path

// The only file of the command line that sees a LibrarySession: everything else is compiled against
// LibraryReads and LibraryWrites. `CommandBoundaryTest` fails on another file importing it.

/** [LibraryReads] over an open session: reads of its facets, each flow read once. */
internal class SessionReads(
    private val session: LibrarySession,
    override val root: Path,
) : LibraryReads {
    override suspend fun documents(
        filter: LibraryFilter,
        sort: LibrarySort,
    ): List<DocListItem> = session.documents.observeDocuments(filter, sort).first()

    override suspend fun sortedDocuments(
        filter: LibraryFilter,
        sort: LibrarySort,
    ): List<DocListItem> = session.documents.sortedDocuments(filter, sort)

    override suspend fun search(
        query: String,
        limit: Int,
    ): List<DocListItem> = session.documents.searchDocuments(query, limit)

    override suspend fun document(docId: String): DocListItem? = session.documents.observeDoc(docId).first()

    override suspend fun liveDocuments(docIds: List<String>): List<DocListItem> =
        session.documents.liveDocuments(docIds)

    override suspend fun docIdsWithPrefix(
        prefix: String,
        limit: Int,
    ): List<String> = session.documents.docIdsWithPrefix(prefix, limit)

    override suspend fun trashed(): List<DocListItem> = session.documents.observeTrashed().first()

    override suspend fun history(docId: String): List<DocumentHistoryRecord> = session.documents.history(docId)

    override suspend fun tags(): List<TagInfo> = session.tags.observeTags().first()

    override suspend fun fields(): List<FieldDef> = session.fieldRegistry.current()

    override suspend fun fieldValues(
        key: String,
        limit: Int,
    ): List<String> = session.fieldRegistry.distinctValues(key, limit).first()

    override suspend fun savedViews(): List<SavedView> = session.savedViews.observeSavedViews().first()

    override suspend fun reviewMode(): ReviewMode = session.reviewConfig.reviewMode.first()

    override suspend fun text(docId: String): String? = session.content.extractedText(docId)

    override suspend fun streamDocument(
        docId: String,
        sink: (ByteArray, Int) -> Unit,
    ): Boolean = session.content.streamDocument(docId, sink)

    override suspend fun streamBakedCopy(
        docId: String,
        sink: (ByteArray, Int) -> Unit,
    ): Boolean = session.content.streamBakedCopy(docId, sink)

    override suspend fun counts(): LibraryDiagnostics = session.maintenance.counts()

    override suspend fun writeBlock(): WriteBlock? = session.writeBlock.value
}

/** [LibraryWrites] over an open session: the reads, and the writes the command line offers. */
internal class SessionWrites(
    private val session: LibrarySession,
    root: Path,
) : LibraryWrites,
    LibraryReads by SessionReads(session, root) {
    override suspend fun importPdf(
        source: Path,
        name: String,
    ): ImportOutcome = session.ingest.importPdf(ExternalSource(source), name)

    override suspend fun addTag(
        docIds: List<String>,
        tag: String,
    ) = session.meta.addTag(docIds, tag)

    override suspend fun removeTag(
        docIds: List<String>,
        tag: String,
    ) = session.meta.removeTag(docIds, tag)

    override suspend fun applyEdits(
        docIds: List<String>,
        addTags: List<String>,
        fields: Map<String, String?>,
        fillOnly: Boolean,
    ) = session.meta.applyEdits(docIds, addTags, fields, fillOnly)

    override suspend fun setReviewed(
        docIds: List<String>,
        reviewed: Boolean,
    ) = session.meta.setReviewed(docIds, reviewed)

    override suspend fun rename(
        docId: String,
        newFileName: String,
    ): RelocationOutcome = session.docLifecycle.renameFile(docId, newFileName)

    override suspend fun move(
        docId: String,
        newFolder: String,
    ): RelocationOutcome = session.docLifecycle.moveFile(docId, newFolder)

    override suspend fun trash(docId: String): Boolean = session.docLifecycle.trashDoc(docId) != null

    override suspend fun restore(docId: String) = session.docLifecycle.restoreDoc(docId)

    override suspend fun rescan(): ScanReport = session.ingest.rescan()
}

/** A library a host has open, or opens when first asked: its session and its folder. */
internal class OpenLibrary(
    val session: LibrarySession,
    val root: Path,
)

/**
 * The gate over a session a host provides. [library] is asked for only once the mode allows the
 * command, so a refused command opens nothing; in read-only mode no [SessionWrites] is ever built.
 */
internal class SessionGate(
    private val mode: () -> CliAccess,
    private val library: suspend () -> OpenLibrary,
) : LibraryGate {
    override suspend fun <T> reading(block: suspend (LibraryReads) -> T): T {
        if (!mode().enabled) throw CliFailure(Exit.DISABLED, DISABLED_MESSAGE)
        val open = library()
        return block(SessionReads(open.session, open.root))
    }

    override suspend fun <T> writing(block: suspend (LibraryWrites) -> T): T {
        val now = mode()
        if (!now.enabled) throw CliFailure(Exit.DISABLED, DISABLED_MESSAGE)
        if (!now.writes) throw CliFailure(Exit.NEEDS_WRITE, READ_ONLY_MESSAGE)
        val open = library()
        return block(SessionWrites(open.session, open.root))
    }

    private companion object {
        const val DISABLED_MESSAGE =
            "Command-line access is off. Turn it on in the app: $ACCESS_SETTING."
        const val READ_ONLY_MESSAGE =
            "The command line may only read this library. To let it make changes, turn on " +
                "\"Allow changes\" in the app: $ACCESS_SETTING."
    }
}
