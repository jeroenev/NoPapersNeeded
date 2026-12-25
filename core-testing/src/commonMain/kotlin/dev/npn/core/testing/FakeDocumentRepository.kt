package dev.npn.core.testing

import dev.npn.core.app.Doc
import dev.npn.core.app.DocListItem
import dev.npn.core.app.DocumentRepository
import dev.npn.core.app.LibraryFilter
import dev.npn.core.history.DocumentHistoryRecord
import dev.npn.core.index.DuplicateReport
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.LibrarySort
import dev.npn.core.model.OcrState
import dev.npn.core.model.ReviewMode
import dev.npn.core.ocr.OcrEngineRef
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/**
 * A document as the repository reads it back: the well-known fields given here are its field map,
 * so `title`/`correspondent` read through it exactly as for a folded document.
 */
fun doc(
    docId: String,
    fileName: String = "$docId.pdf",
    relPath: String = fileName,
    reviewed: Boolean = false,
    correspondent: String? = null,
    docType: String? = null,
    docDate: String? = null,
    title: String? = null,
    notes: String? = null,
    trashed: Boolean = false,
    missing: Boolean = false,
    ocrState: OcrState = OcrState.NONE,
    ocrEngine: OcrEngineRef? = null,
    ocrSource: String? = null,
    /** Extra field values, for keys [doc] does not name itself. */
    fields: Map<String, String> = emptyMap(),
): Doc =
    Doc(
        docId = docId,
        relPath = relPath,
        fileName = fileName,
        displayTitle = title?.takeIf { it.isNotBlank() } ?: fileName,
        size = 0L,
        pageCount = null,
        createdAt = 0L,
        reviewed = reviewed,
        fields =
            buildMap {
                title?.let { put(FieldKeys.TITLE, it) }
                correspondent?.let { put(FieldKeys.CORRESPONDENT, it) }
                docType?.let { put(FieldKeys.DOC_TYPE, it) }
                docDate?.let { put(FieldKeys.DOC_DATE, it) }
                notes?.let { put(FieldKeys.NOTES, it) }
                putAll(fields)
            },
        trashed = trashed,
        trashedOrigPath = null,
        missing = missing,
        ocrState = ocrState,
        ocrEngine = ocrEngine,
        ocrSource = ocrSource,
        ocrEngineOverride = null,
    )

fun listItem(
    docId: String,
    tags: List<String> = emptyList(),
    snippet: String? = null,
): DocListItem = listItem(doc(docId), tags, snippet)

fun listItem(
    doc: Doc,
    tags: List<String> = emptyList(),
    snippet: String? = null,
): DocListItem = DocListItem(doc = doc, tags = tags, snippet = snippet)

/**
 * Documents backed by [MutableStateFlow]s, so tests can push new emissions. [observeDocuments]
 * narrows [documents] to the filter's docIds and filters nothing else; every document in
 * [documents] is live.
 */
class FakeDocumentRepository : DocumentRepository {
    val documents = MutableStateFlow<List<DocListItem>>(emptyList())
    val singleDoc = MutableStateFlow<DocListItem?>(null)
    val untaggedCount = MutableStateFlow(0)
    val unreviewedOrUntaggedCount = MutableStateFlow(0)
    val trashed = MutableStateFlow<List<DocListItem>>(emptyList())
    val missing = MutableStateFlow<List<Doc>>(emptyList())
    val duplicates = MutableStateFlow<List<DuplicateReport>>(emptyList())

    /** Records every (filter, sort) a caller subscribed with. */
    val observedFilters = mutableListOf<Pair<LibraryFilter, LibrarySort>>()

    /** [documents], narrowed to [LibraryFilter.docIds] when the filter names any; no other filtering. */
    override fun observeDocuments(
        filter: LibraryFilter,
        sort: LibrarySort,
    ): Flow<List<DocListItem>> {
        observedFilters += filter to sort
        if (filter.docIds.isEmpty()) return documents
        return documents.map { list -> list.filter { it.doc.docId in filter.docIds } }
    }

    /** Rows by id, for a test with more than one document on screen; the others read [singleDoc]. */
    val docs = HashMap<String, MutableStateFlow<DocListItem?>>()

    override fun observeDoc(docId: String): Flow<DocListItem?> = docs[docId] ?: singleDoc

    /** What [successorOf] says a rewrite made of a document, by its old id. */
    val successors = HashMap<String, String>()

    override suspend fun successorOf(docId: String): String? = successors[docId]

    /** [documents], as [observeDocuments] narrows them by id; the sort and any query are left alone. */
    override suspend fun sortedDocuments(
        filter: LibraryFilter,
        sort: LibrarySort,
    ): List<DocListItem> = documents.value.filter { filter.docIds.isEmpty() || it.doc.docId in filter.docIds }

    /** Every (query, limit) [searchDocuments] was called with. */
    val searches = mutableListOf<Pair<String, Int>>()

    /** [documents] up to the limit, whatever the query: a test chooses what a search finds. */
    override suspend fun searchDocuments(
        query: String,
        limit: Int,
    ): List<DocListItem> {
        searches += query to limit
        return documents.value.take(limit)
    }

    override fun observeReviewQueueCount(mode: ReviewMode): Flow<Int> =
        when (mode) {
            ReviewMode.UNTAGGED_ONLY -> untaggedCount
            ReviewMode.INBOX_WORKFLOW -> unreviewedOrUntaggedCount
        }

    override fun observeTrashed(): Flow<List<DocListItem>> = trashed

    override fun observeMissing(): Flow<List<Doc>> = missing

    override fun observeDuplicates(): Flow<List<DuplicateReport>> = duplicates

    /** Backing list returned by [history]; tests mutate it to drive the history panel. */
    var historyList: List<DocumentHistoryRecord> = emptyList()

    var historyError: Throwable? = null
    var historyCalls: Int = 0

    override suspend fun history(docId: String): List<DocumentHistoryRecord> {
        historyCalls++
        historyError?.let { throw it }
        return historyList
    }

    /** Backing suggestions returned by [searchSuggestions]. */
    var suggestionsList: List<String> = emptyList()

    override suspend fun searchSuggestions(
        query: String,
        limit: Int,
    ): List<String> = suggestionsList.filter { it.startsWith(query, ignoreCase = true) }.take(limit)

    override suspend fun tagsForDocuments(docIds: List<String>): Map<String, List<String>> =
        documents.value
            .filter { it.doc.docId in docIds }
            .associate { it.doc.docId to it.tags }

    override suspend fun liveDocuments(docIds: List<String>): List<DocListItem> =
        documents.value.filter { it.doc.docId in docIds }

    /** The ids of [documents], [trashed] and [missing] that start with [prefix]. */
    override suspend fun docIdsWithPrefix(
        prefix: String,
        limit: Int,
    ): List<String> =
        (documents.value.map { it.doc.docId } + trashed.value.map { it.doc.docId } + missing.value.map { it.docId })
            .filter { it.startsWith(prefix) }
            .distinct()
            .sorted()
            .take(limit.coerceAtLeast(0))
}
