@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.npn.app.ui.detail

import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.npn.app.FreshFakes
import dev.npn.app.ui.closing
import dev.npn.app.ui.hostedScene
import dev.npn.app.ui.onUiThread
import dev.npn.app.ui.texts
import dev.npn.app.ui.viewModelStoreOwner
import dev.npn.core.app.DocListItem
import dev.npn.core.testing.FakeMetadataWriter
import dev.npn.core.testing.doc
import dev.npn.core.testing.listItem
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/** An open document's view when its file is rewritten under it, as its hosts compose it. */
class FollowedDocumentTest {
    @BeforeTest
    fun installMain() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun resetMain() = Dispatchers.resetMain()

    /** The view opened as "old" goes on with the document it became, on the page it showed. */
    @Test
    fun aViewGoesOnWithTheRewrittenDocumentOnTheSamePage() =
        onUiThread {
            val fakes = FreshFakes()
            val oldRow = MutableStateFlow<DocListItem?>(listItem(doc("old", title = "Water bill")))
            val newRow = MutableStateFlow<DocListItem?>(null)
            fakes.session.content.pageCountValue = 5
            fakes.session.documents.docs["old"] = oldRow
            fakes.session.documents.docs["new"] = newRow
            val drafts = DocumentDrafts(FakeMetadataWriter(), CoroutineScope(Dispatchers.Unconfined))
            val store = viewModelStoreOwner()
            var closed = false

            fun viewModel(docId: String) = store.viewModelStore[docId] as DocDetailViewModel
            val scene =
                hostedScene(WIDTH, HEIGHT, LocalDocumentDrafts provides drafts) {
                    DocumentView(
                        docId = "old",
                        session = fakes.session,
                        settings = fakes.settings,
                        viewModels = store,
                        snackbar = SnackbarHostState(),
                        onClose = { closed = true },
                        onReviewNext = {},
                        hasNext = false,
                    ) { shownDocId, loadState, _, _ ->
                        Text("$shownDocId ${loadState::class.simpleName}")
                    }
                }
            scene.closing {
                fun shown(): List<String> {
                    repeat(FRAMES) { render() }
                    return texts()
                }
                shown() shouldContain "old Present"
                viewModel("old").goToPage(3)
                shown()

                fakes.session.documents.successors["old"] = "new"
                oldRow.value = listItem(doc("old").copy(deleted = true))
                shown() shouldContain "old Loading"

                newRow.value = listItem(doc("new", title = "Water bill"))
                shown() shouldContain "new Present"
                viewModel("new")
                    .ui.value.pageIndex shouldBe 3

                // From here on the page is the new document's: trashing it closes the page it opened as.
                viewModel("new").trash()
                shown()
                closed shouldBe true
                fakes.session.docLifecycle.trashedDocs shouldContain "new"
            }
        }

    /** The page goes along to the document's successor, and not to the next document in the same place. */
    @Test
    fun thePageShownIsTheDocumentsOwn() =
        onUiThread {
            val fakes = FreshFakes()
            fakes.session.content.pageCountValue = 5
            for (id in listOf("old", "new", "next")) fakes.session.documents.docs[id] = MutableStateFlow(listItem(id))
            val drafts = DocumentDrafts(FakeMetadataWriter(), CoroutineScope(Dispatchers.Unconfined))
            val store = viewModelStoreOwner()
            var selected by mutableStateOf("old")
            val built = mutableListOf<Pair<String, Int>>()
            val scene =
                hostedScene(WIDTH, HEIGHT, LocalDocumentDrafts provides drafts) {
                    followedDocument(selected, store) { id, page ->
                        built += id to page
                        DocDetailViewModel(id, fakes.session, fakes.settings, initialPage = page)
                    }
                }
            scene.closing {
                repeat(FRAMES) { render() }
                (store.viewModelStore["old"] as DocDetailViewModel).goToPage(3)
                repeat(FRAMES) { render() }
                fakes.session.documents.successors["old"] = "new"
                fakes.session.documents.docs
                    .getValue("old")
                    .value = null
                repeat(FRAMES) { render() }
                selected = "next"
                repeat(FRAMES) { render() }

                built shouldBe listOf("old" to 0, "new" to 3, "next" to 0)
            }
        }

    /** The user moves on in the very frame the rewrite comes in: that is the old document's, not the next one's. */
    @Test
    fun aRewriteIsNotTakenForThatOfTheDocumentSelectedNext() =
        onUiThread {
            val fakes = FreshFakes()
            val newRow = MutableStateFlow<DocListItem?>(null)
            fakes.session.documents.docs["old"] = MutableStateFlow(listItem(doc("old").copy(deleted = true)))
            fakes.session.documents.docs["new"] = newRow
            fakes.session.documents.docs["next"] = MutableStateFlow(listItem("next"))
            fakes.session.documents.successors["old"] = "new"
            val drafts = DocumentDrafts(FakeMetadataWriter(), CoroutineScope(Dispatchers.Unconfined))
            drafts.field("next", "amount", "12,x", persisted = null, refused = true)
            val store = viewModelStoreOwner()
            var selected by mutableStateOf("old")
            val scene =
                hostedScene(WIDTH, HEIGHT, LocalDocumentDrafts provides drafts) {
                    val vm =
                        followedDocument(selected, store) { id, page ->
                            DocDetailViewModel(id, fakes.session, fakes.settings, initialPage = page)
                        }
                    Text("shows ${vm.docId}")
                }
            scene.closing {
                repeat(FRAMES) { render() }
                texts() shouldContain "shows old"

                newRow.value = listItem("new")
                selected = "next"
                repeat(FRAMES) { render() }

                texts() shouldContain "shows next"
                drafts.state.keys shouldBe setOf("next")
            }
        }

    private companion object {
        const val WIDTH = 400
        const val HEIGHT = 300
        const val FRAMES = 5
    }
}
