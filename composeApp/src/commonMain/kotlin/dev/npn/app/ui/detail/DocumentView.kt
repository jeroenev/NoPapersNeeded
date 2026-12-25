package dev.npn.app.ui.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.npn.app.ui.common.SnackbarMessages
import dev.npn.core.app.DocListItem
import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.SettingsRepository

/**
 * One document as both the detail screen and the library's side panel show it, wired to its
 * [DocDetailViewModel]: the viewmodel's messages go to [snackbar], and [frame] lays out the rest
 * with the host's own chrome. It gets the id the document has now, which is another than [docId] once
 * its file was rewritten ([followedDocument]), its [DocLoadState], the document actions for a top
 * bar or header (given whether the bar is compact), and the editor: the page viewer, with
 * [viewerModifier], and the metadata tabs under one save model.
 *
 * [onClose] runs once the document left the library from here (trashed, or split into new
 * documents), as the viewmodel's [DetailUiState.left] reports.
 * [onReviewNext] and [hasNext] drive the save bar's "mark reviewed" button.
 *
 * The viewmodel is the one in [viewModels], the document's own store, which every host showing the
 * document shares: expanding the side panel into the detail screen keeps its page, its loaded text
 * and history, and AI suggestions already paid for. Built on first use, seeded with [searchQuery]'s
 * terms and, when the caller already has the row, [initialItem]; the seeds are read once, so a host
 * showing it again with other seeds (a recreated window whose browse order is gone) finds the same
 * viewmodel rather than a second one.
 *
 * The page is the one thing here a restored process would visibly lose, and no back-stack entry
 * saves the document's store, so this view saves the page shown, and a viewmodel it builds starts
 * there. One the store still holds keeps its own page.
 */
@Composable
internal fun DocumentView(
    docId: String,
    session: LibrarySession,
    settings: SettingsRepository,
    /** The document's own viewmodel store, shared by the hosts showing it. */
    viewModels: ViewModelStoreOwner,
    snackbar: SnackbarHostState,
    onClose: () -> Unit,
    onReviewNext: () -> Unit,
    hasNext: Boolean,
    modifier: Modifier = Modifier,
    viewerModifier: Modifier = Modifier,
    searchQuery: String? = null,
    initialItem: DocListItem? = null,
    /** The compact detail's peek sheet; null leaves the tabbed panel (the wide layout and side panel). */
    peekSheet: PeekSheetState? = null,
    /**
     * Whether swiping the page preview may turn its pages. False on the compact detail's document
     * pager, where a horizontal swipe walks to the next document instead; page controls and keys
     * still turn the PDF's pages there.
     */
    swipePreviewPages: Boolean = true,
    frame: @Composable (
        shownDocId: String,
        loadState: DocLoadState,
        actions: @Composable (compact: Boolean) -> Unit,
        editor: @Composable (Modifier) -> Unit,
    ) -> Unit,
) {
    // What outlives this view (a trash and its Undo) is shown by the library shell, not [snackbar].
    val drafts = LocalDocumentDrafts.current
    val notices = drafts.notices

    val vm =
        followedDocument(docId, viewModels) { id, page ->
            DocDetailViewModel(
                id,
                session,
                settings,
                searchQuery,
                initialItem?.takeIf { it.doc.docId == id },
                initialPage = page,
                notices = notices,
            )
        }
    SnackbarMessages(vm.messages, snackbar)
    val ui by vm.ui.collectAsStateWithLifecycle()
    val metadata by vm.metadata.collectAsStateWithLifecycle()
    val currentOnClose by rememberUpdatedState(onClose)
    DisposableEffect(ui.left) {
        if (ui.left) {
            vm.closed()
            currentOnClose()
        }
        onDispose {}
    }

    Box(modifier) {
        frame(
            vm.docId,
            metadata.document.loadState,
            { compact ->
                metadata.document.item?.let { item ->
                    // The document as its draft shows it: an action that reads its metadata (and the
                    // name a shared copy gets) sees what the panel shows, saved first.
                    val edited = (drafts.state[vm.docId] ?: DocumentDraft()).overlay(item)
                    val persisted = rememberUpdatedState(item.doc.fields)
                    val title = rememberUpdatedState(edited.doc.displayTitle)
                    val actions = remember(vm, drafts) { SavedFirstActions(vm, drafts, vm.docId, persisted, title) }
                    DocActions(item = edited, state = ui, actions = actions, compact = compact)
                }
            },
            { editorModifier ->
                DocumentEditor(
                    state = metadata,
                    writes = vm,
                    onReviewNext = onReviewNext,
                    hasNext = hasNext,
                    preview = { previewModifier ->
                        // Keyed on the document: the viewer's remembered state (page-bitmap cache,
                        // pager position, zoom) must not survive a document switch, or it would
                        // briefly show the previous document's rendered pages.
                        key(vm.docId) {
                            PageViewer(
                                initialPage = ui.pageIndex,
                                pageCount = ui.pageCount,
                                render = vm::renderPage,
                                onPageChange = vm::goToPage,
                                onRetryPageCount = vm::retryPageCount,
                                modifier = previewModifier.then(viewerModifier),
                                swipePages = swipePreviewPages,
                            )
                        }
                    },
                    modifier = editorModifier,
                    peekSheet = peekSheet,
                )
            },
        )
    }
}
