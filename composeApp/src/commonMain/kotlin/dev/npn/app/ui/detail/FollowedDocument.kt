package dev.npn.app.ui.detail

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * The viewmodel of the document that opened as [docId], from its store [viewModels], which [build]
 * makes on first use for the id and the page it is given.
 *
 * A document's id is the hash of its file, so a rewrite of the file (a bake in place here, or another
 * device's arriving by sync) gives it a new one while it is on screen. The view then goes on with the
 * viewmodel of the document it became ([DocLoadState.Replaced]), in the same store. Its host still
 * knows it as [docId], and keeps its place, its browse order and the page shown by that; what is
 * written goes to the viewmodel's own [DocDetailViewModel.docId]. The page shown and an unsaved entry
 * ([DocumentDrafts.follow]) move along; the page is saved here too, for a restored process.
 */
@Composable
internal fun followedDocument(
    docId: String,
    viewModels: ViewModelStoreOwner,
    build: (docId: String, initialPage: Int) -> DocDetailViewModel,
): DocDetailViewModel {
    val drafts = LocalDocumentDrafts.current
    var current by rememberSaveable(docId) { mutableStateOf(docId) }
    var shownPage by rememberSaveable(docId) { mutableIntStateOf(0) }

    @Suppress("ViewModelInjection") // Not a parameter's default: which document it is for changes here.
    val vm = viewModel(viewModelStoreOwner = viewModels, key = current) { build(current, shownPage) }
    // Keyed: for a frame, the state collected would still be the one of the viewmodel before.
    val metadata by key(vm) { vm.metadata.collectAsStateWithLifecycle() }
    val ui by key(vm) { vm.ui.collectAsStateWithLifecycle() }
    val page = ui.pageIndex
    val successor = (metadata.document.loadState as? DocLoadState.Replaced)?.by
    SideEffect {
        shownPage = page
        if (successor != null) {
            drafts.follow(vm.docId, successor)
            current = successor
        }
    }
    return vm
}
