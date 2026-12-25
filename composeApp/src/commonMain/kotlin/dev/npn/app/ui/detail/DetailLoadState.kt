package dev.npn.app.ui.detail

import androidx.compose.runtime.Immutable
import dev.npn.core.app.DocListItem
import dev.npn.core.app.DocumentRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.transformLatest
import kotlin.time.Duration.Companion.seconds

/**
 * Whether the document row itself has resolved. [observeDoc] emits null both before the first
 * query lands *and* when the document is gone, and the two must not look the same: showing the
 * "unavailable" surface before the first emission is the false-negative flash this models away.
 *
 * The viewmodel only downgrades to [Missing] once it has seen at least one emission (or was never
 * seeded with a row), so [Loading] genuinely means "not resolved yet".
 */
@Immutable
sealed interface DocLoadState {
    /** No row yet and none has been observed; keep the surface neutral rather than "unavailable". */
    data object Loading : DocLoadState

    /** The row is here; render it. */
    data class Present(
        val item: DocListItem,
    ) : DocLoadState

    /** Observed and confirmed absent: trashed, or deleted on another replica while open. */
    data object Missing : DocLoadState

    /**
     * Superseded by a document whose row has not come in time, as its file may be minutes behind the
     * word of it in a sync, or never come. Shown as [Missing], but what shows it stays open for it.
     */
    data object Awaited : DocLoadState

    /**
     * Superseded by [by], the document its rewritten file made of it (a bake in place, here or on
     * another device), whose row is here: the view goes on with that one ([followedDocument]).
     */
    data class Replaced(
        val by: String,
    ) : DocLoadState
}

/** The row when [DocLoadState.Present]; null while loading and for a document that is gone. */
val DocLoadState.item: DocListItem? get() = (this as? DocLoadState.Present)?.item

/** This row's state on its own: missing files still carry editable metadata; lifecycle tombstones do not. */
internal fun DocListItem?.loadState(): DocLoadState =
    this?.takeUnless { it.doc.trashed || it.doc.deleted }?.let(DocLoadState::Present) ?: DocLoadState.Missing

/**
 * The [DocLoadState] of [docId] as the library changes. Without a live row, the journal is asked what
 * the document became. A successor without a row of its own yet is still [DocLoadState.Loading]: the
 * library leaves a file it wrote alone for a few seconds before indexing it, and a sync can carry the
 * rewrite's event in ahead of the file. After [SUCCESSOR_WAIT] it is [DocLoadState.Awaited] until the
 * row does come.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun DocumentRepository.observeLoadState(docId: String): Flow<DocLoadState> =
    observeDoc(docId)
        .mapLatest { item ->
            val own = item.loadState()
            own to if (own is DocLoadState.Missing) successorOf(docId) else null
        }.distinctUntilChanged()
        .flatMapLatest { (own, successor) ->
            if (successor == null) flowOf(own) else observeReplacedBy(successor)
        }.distinctUntilChanged()

@OptIn(ExperimentalCoroutinesApi::class)
private fun DocumentRepository.observeReplacedBy(successor: String): Flow<DocLoadState> =
    observeDoc(successor)
        .map { item -> item?.loadState() }
        .distinctUntilChanged()
        .transformLatest { state ->
            if (state == null) {
                emit(DocLoadState.Loading)
                delay(SUCCESSOR_WAIT)
                emit(DocLoadState.Awaited)
            } else {
                emit(if (state is DocLoadState.Present) DocLoadState.Replaced(successor) else DocLoadState.Missing)
            }
        }

/** How long a rewritten document's new row is waited for before its page says it is unavailable. */
private val SUCCESSOR_WAIT = 15.seconds

/**
 * Page count as an explicit lifecycle rather than a bare `Int` where 0 doubled as both "loading"
 * and "empty". The viewer keyed its spinner off `count <= 0`, so a genuine failure (a corrupt or
 * unreadable PDF) span forever; these cases are now distinct and each gets its own surface, with
 * [Failed] carrying a retry.
 */
@Immutable
sealed interface PageCountState {
    data object Loading : PageCountState

    data class Ready(
        val count: Int,
    ) : PageCountState

    /** The document opened but reported no pages; not an error, but not a viewer either. */
    data object Empty : PageCountState

    /** Resolving the count failed (unreadable/corrupt file, or the doc is gone). Offers a retry. */
    data object Failed : PageCountState
}

/** The number of pages to page through, or 0 when there is nothing (or nothing yet) to show. */
val PageCountState.count: Int
    get() = (this as? PageCountState.Ready)?.count ?: 0

/** Resolve a nullable page-count result into a [PageCountState]: null is a failure, 0 is empty. */
internal fun pageCountStateOf(count: Int?): PageCountState =
    when {
        count == null -> PageCountState.Failed
        count <= 0 -> PageCountState.Empty
        else -> PageCountState.Ready(count)
    }
