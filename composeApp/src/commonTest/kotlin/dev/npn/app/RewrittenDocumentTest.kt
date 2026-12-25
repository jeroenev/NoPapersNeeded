package dev.npn.app

import dev.npn.app.ui.common.uiText
import dev.npn.app.ui.detail.DocDetailViewModel
import dev.npn.app.ui.detail.DocLoadState
import dev.npn.app.ui.detail.DocumentDrafts
import dev.npn.app.ui.library.LibraryViewModel
import dev.npn.app.ui.library.PreviewedDocument
import dev.npn.core.app.DocListItem
import dev.npn.core.model.FieldKeys
import dev.npn.core.testing.FakeMetadataWriter
import dev.npn.core.testing.doc
import dev.npn.core.testing.listItem
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A document whose file is rewritten while it is on screen (a bake in place here, or another device's
 * arriving by sync) gets a new id: the old row goes, and the new one can follow seconds later.
 */
class RewrittenDocumentTest : FakeSessionTest() {
    private val oldRow = MutableStateFlow<DocListItem?>(listItem("old"))
    private val newRow = MutableStateFlow<DocListItem?>(null)

    init {
        session.documents.docs["old"] = oldRow
        session.documents.docs["new"] = newRow
    }

    /** What the library does with "old" when the word of its rewrite is folded. */
    private fun supersede() {
        session.documents.successors["old"] = "new"
        oldRow.value = listItem(doc("old").copy(deleted = true))
    }

    private fun TestScope.states(): () -> DocLoadState {
        val model = liveDocDetailVm(session, "old")
        runCurrent()
        return {
            runCurrent()
            model.metadata.value.document.loadState
        }
    }

    @Test
    fun aRewrittenDocumentIsAwaitedAndThenReplaced() =
        runTest(dispatcher) {
            val state = states()
            state() shouldBe DocLoadState.Present(listItem("old"))

            supersede()
            state() shouldBe DocLoadState.Loading
            advanceTimeBy(4.seconds)
            state() shouldBe DocLoadState.Loading

            newRow.value = listItem("new")
            state() shouldBe DocLoadState.Replaced("new")
        }

    /** Its file may never come, or take minutes: the page stops waiting, and still goes on once it is in. */
    @Test
    fun aRewrittenFileThatDoesNotArriveIsUnavailableUntilItDoes() =
        runTest(dispatcher) {
            val state = states()
            supersede()
            state() shouldBe DocLoadState.Loading
            advanceTimeBy(1.minutes)
            state() shouldBe DocLoadState.Awaited

            newRow.value = listItem("new")
            state() shouldBe DocLoadState.Replaced("new")
        }

    @Test
    fun aRewrittenDocumentInTheTrashIsMissing() =
        runTest(dispatcher) {
            val state = states()
            newRow.value = listItem(doc("new", trashed = true))
            supersede()
            state() shouldBe DocLoadState.Missing
        }

    /** The viewmodel that baked leaves the screen with its messages, so the library's notices say it. */
    @Test
    fun aBakeReportsThroughTheNoticesThatOutliveItsPage() =
        runTest(dispatcher) {
            val drafts = DocumentDrafts(FakeMetadataWriter(), backgroundScope)
            val model = DocDetailViewModel("old", session, settings, notices = drafts.notices)
            val own = collecting(model.messages)
            val notices = collecting(drafts.notices.messages)

            model.bakeInPlace()
            runCurrent()

            notices.map { it.text } shouldContainExactly listOf(uiText(Res.string.detail_baked_in_place))
            own.shouldBeEmpty()
        }

    private val other = listItem("other")

    /** The side panel over the results "old" and "other", previewing "old". */
    private fun TestScope.panel(): Pair<LibraryViewModel, () -> PreviewedDocument?> {
        session.documents.documents.value = listOf(listItem("old"), other)
        val model = LibraryViewModel(session, settings)
        collecting(model.previewed)
        model.preview("old")
        return model to {
            runCurrent()
            model.previewed.value
        }
    }

    @Test
    fun theSidePanelStaysOpenThroughARewriteAndGoesOnWithItsDocument() =
        runTest(dispatcher) {
            val (_, previewed) = panel()
            previewed() shouldBe PreviewedDocument("old", listItem("old"))

            supersede()
            session.documents.documents.value = listOf(other)
            previewed() shouldBe PreviewedDocument("old", listItem("old"))
            advanceTimeBy(4.seconds)
            previewed() shouldBe PreviewedDocument("old", listItem("old"))

            // The row is in before the results are read again: the panel does not blink.
            newRow.value = listItem("new")
            previewed() shouldBe PreviewedDocument("old", listItem("old"))
            session.documents.documents.value = listOf(listItem("new"), other)
            previewed() shouldBe PreviewedDocument("old", listItem("new"))
        }

    /** Word of the rewrite can be here long before the file is: the panel says so rather than closing. */
    @Test
    fun theSidePanelStaysOpenForARewrittenFileThatTakesMinutes() =
        runTest(dispatcher) {
            val (_, previewed) = panel()
            previewed()
            supersede()
            session.documents.documents.value = listOf(other)
            advanceTimeBy(5.minutes)
            previewed() shouldBe PreviewedDocument("old", listItem("old"))

            newRow.value = listItem("new")
            session.documents.documents.value = listOf(listItem("new"), other)
            previewed() shouldBe PreviewedDocument("old", listItem("new"))
        }

    /**
     * The file can come in ahead of the word of its rewrite. Until that is here the old document's file
     * is only gone, which closes the panel; it opens again on what the document became.
     */
    @Test
    fun theSidePanelReturnsWhenWordOfTheRewriteFollowsTheFile() =
        runTest(dispatcher) {
            val (_, previewed) = panel()
            previewed()
            oldRow.value = listItem(doc("old", missing = true))
            newRow.value = listItem("new")
            session.documents.documents.value = listOf(listItem("new"), other)
            previewed() shouldBe null

            supersede()
            previewed() shouldBe PreviewedDocument("old", listItem("new"))
        }

    @Test
    fun theSidePanelClosesForADocumentThatLeftTheResultsOtherwise() =
        runTest(dispatcher) {
            val (model, previewed) = panel()
            previewed()

            // Filtered out: the document is still there, only not listed.
            session.documents.documents.value = listOf(other)
            previewed() shouldBe null
            session.documents.documents.value = listOf(listItem("old"), other)
            previewed() shouldBe PreviewedDocument("old", listItem("old"))

            // Trashed.
            oldRow.value = listItem(doc("old", trashed = true))
            session.documents.documents.value = listOf(other)
            previewed() shouldBe null

            model.preview("other")
            previewed() shouldBe PreviewedDocument("other", other)
        }

    /** The rewritten document is one the results leave out: the panel closes once they had time to list it. */
    @Test
    fun theSidePanelClosesForARewrittenDocumentTheResultsLeaveOut() =
        runTest(dispatcher) {
            val (_, previewed) = panel()
            previewed()
            newRow.value = listItem("new")
            supersede()
            session.documents.documents.value = listOf(other)
            advanceTimeBy(2.seconds)
            previewed() shouldBe null
        }

    /** An entry its field refuses can be saved nowhere, so it goes where the user can still correct it. */
    @Test
    fun anUnsavedEntryGoesOnWithTheRewrittenDocument() =
        runTest(dispatcher) {
            val writer = FakeMetadataWriter()
            val drafts = DocumentDrafts(writer, backgroundScope)
            drafts.field("old", "amount", "12,x", persisted = null, refused = true)
            drafts.field("old", FieldKeys.TITLE, "Typed before", persisted = null)
            drafts.field("new", FieldKeys.TITLE, "Typed since", persisted = null)

            drafts.follow("old", "new")

            drafts.state.keys shouldBe setOf("new")
            drafts.state.getValue("new").let {
                it.fields shouldBe mapOf("amount" to "12,x", FieldKeys.TITLE to "Typed since")
                it.refused shouldBe setOf("amount")
            }
            drafts.follow("old", "new")
            drafts.state.keys shouldBe setOf("new")
        }

    /** A save under way lands on the old id, whose metadata the new one shows: its draft is not split in two. */
    @Test
    fun aDraftBeingSavedStaysWhereItIsSaved() =
        runTest(dispatcher) {
            val writer = FakeMetadataWriter()
            val drafts = DocumentDrafts(writer, backgroundScope)
            drafts.field("old", FieldKeys.TITLE, "Typed", persisted = null)
            drafts.left("old", emptyMap(), "Old")

            drafts.follow("old", "new")
            drafts.state.keys shouldBe setOf("old")
            runCurrent()

            writer.batchedEdits.map { it.docIds to it.fields } shouldContainExactly
                listOf(listOf("old") to mapOf(FieldKeys.TITLE to "Typed"))
        }

    /** The resume banner offers what was typed during that save, and opening it goes on to the new one. */
    @Test
    fun whatIsTypedDuringThatSaveIsKeptUntilItIsOpenedAgain() =
        runTest(dispatcher) {
            val drafts = DocumentDrafts(FakeMetadataWriter(), backgroundScope)
            drafts.field("old", FieldKeys.TITLE, "Typed", persisted = null)
            drafts.left("old", emptyMap(), "Old")
            drafts.field("old", "amount", "12,x", persisted = null, refused = true)
            drafts.follow("old", "new")
            runCurrent()

            drafts.state.getValue("old").let {
                it.dirty shouldBe true
                it.saving shouldBe false
            }
            drafts.follow("old", "new")
            drafts.state.mapValues { it.value.fields } shouldBe mapOf("new" to mapOf("amount" to "12,x"))
        }
}
