package dev.npn.app

import dev.npn.app.ui.common.uiText
import dev.npn.app.ui.library.LibraryDialog
import dev.npn.app.ui.library.LibraryViewModel
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test

/** Bulk trash from the library selection, and the Undo message that takes it back. */
class LibraryTrashTest : FakeSessionTest() {
    private fun vm() = LibraryViewModel(session, settings)

    /** Select [ids] and press bulk trash; the caller runs what that starts. */
    private fun TestScope.trash(
        model: LibraryViewModel,
        vararg ids: String,
    ) {
        model.startSelection(ids.first())
        ids.drop(1).forEach(model::toggleSelection)
        runCurrent()
        model.bulkTrash()
    }

    /**
     * A restored process still asks to trash the selection the user was confirming; the Undo of a
     * trash already done is a message, which goes with the process (it is transient).
     */
    @Test
    fun aRestoredProcessKeepsTheTrashConfirmationOverTheSelection() =
        runTest(dispatcher) {
            val screen = recreatable { LibraryViewModel(session, settings, it) }
            screen.vm.startSelection("d1")
            screen.vm.bulkTrash()
            advanceUntilIdle()
            screen.vm.startSelection("d2")
            screen.vm.toggleSelection("d3")
            screen.vm.openDialog(LibraryDialog.ConfirmTrash)

            val restored = screen.recreate(this, { combine(it.ui, it.dialog, ::Pair) })
            restored.ui.value.selected shouldBe setOf("d2", "d3")
            collecting(restored.messages).shouldBeEmpty()
        }

    @Test
    fun bulkTrashAllSucceedClearsSelection() =
        runTest(dispatcher) {
            val model = vm()
            trash(model, "d1", "d2", "d3")
            advanceUntilIdle()
            session.docLifecycle.trashedDocs shouldContainExactlyInAnyOrder listOf("d1", "d2", "d3")
            model.ui.value.selected shouldBe emptySet()
            model.ui.value.selectionMode shouldBe false
        }

    @Test
    fun bulkTrashOffersAnUndoThatRestoresTheTrashedIds() =
        runTest(dispatcher) {
            val model = vm()
            val messages = collecting(model.messages)
            trash(model, "d1", "d2")
            advanceUntilIdle()

            val undo = messages.single()
            undo.text shouldBe uiText(Res.plurals.library_moved_to_trash, 2, 2)
            undo.action?.label shouldBe uiText(Res.string.library_undo)
            undo.action?.onPerform?.invoke()
            advanceUntilIdle()
            session.docLifecycle.restoredDocs shouldContainExactly listOf("d1", "d2")
        }

    @Test
    fun bulkTrashPartialFailureUndoesOnlyTrashedIds() =
        runTest(dispatcher) {
            session.docLifecycle.failTrashDocIds = setOf("d2")
            val model = vm()
            val messages = collecting(model.messages)
            trash(model, "d1", "d2", "d3")
            advanceUntilIdle()

            // Only the successfully trashed ids are offered for undo; d2 failed and stays selected.
            messages
                .single { it.action != null }
                .action
                ?.onPerform
                ?.invoke()
            advanceUntilIdle()
            session.docLifecycle.restoredDocs shouldContainExactly listOf("d1", "d3")
        }

    /**
     * A document trashed or deleted elsewhere meanwhile is not this action's: it is neither counted
     * nor offered for Undo, whose restore would undo the other device's trash.
     */
    @Test
    fun bulkTrashLeavesADocumentAlreadyGoneOutOfTheCountAndTheUndo() =
        runTest(dispatcher) {
            session.docLifecycle.goneDocIds = setOf("d2")
            val model = vm()
            val messages = collecting(model.messages)
            trash(model, "d1", "d2", "d3")
            advanceUntilIdle()

            val undo = messages.single()
            undo.text shouldBe uiText(Res.plurals.library_moved_to_trash, 2, 2)
            model.ui.value.selected shouldBe emptySet()
            undo.action?.onPerform?.invoke()
            advanceUntilIdle()
            session.docLifecycle.restoredDocs shouldContainExactly listOf("d1", "d3")
        }

    /** A second press while the first bulk trash runs does not trash the selection again. */
    @Test
    fun aSecondBulkTrashWhileOneRunsDoesNothing() =
        runTest(dispatcher) {
            val gate = CompletableDeferred<Unit>()
            session.docLifecycle.trashGate = gate
            val model = vm()
            val messages = collecting(model.messages.map { it.text })
            trash(model, "d1")
            runCurrent()

            model.bulkTrash()
            gate.complete(Unit)
            advanceUntilIdle()

            session.docLifecycle.trashedDocs shouldContainExactly listOf("d1")
            messages shouldContainExactly listOf(uiText(Res.plurals.library_moved_to_trash, 1, 1))
        }

    /**
     * The selection stays usable while a bulk trash runs: what the user selects meanwhile is theirs,
     * and the trash, once done, takes only its own documents out of it.
     */
    @Test
    fun aBulkTrashLeavesASelectionMadeWhileItRan() =
        runTest(dispatcher) {
            val gate = CompletableDeferred<Unit>()
            session.docLifecycle.trashGate = gate
            val model = vm()
            trash(model, "d1")
            runCurrent()

            model.clearSelection()
            model.startSelection("d2")
            gate.complete(Unit)
            advanceUntilIdle()

            session.docLifecycle.trashedDocs shouldContainExactly listOf("d1")
            model.ui.value.selected shouldBe setOf("d2")
            model.ui.value.selectionMode shouldBe true
        }

    /** A document that failed comes back into the selection only while the user still has it selected. */
    @Test
    fun aFailedBulkTrashKeepsOnlyWhatIsStillSelected() =
        runTest(dispatcher) {
            val gate = CompletableDeferred<Unit>()
            session.apply {
                docLifecycle.trashGate = gate
                docLifecycle.failTrashDocIds = setOf("d1", "d2")
            }
            val model = vm()
            trash(model, "d1", "d2")
            runCurrent()

            model.toggleSelection("d1")
            model.toggleSelection("d3")
            gate.complete(Unit)
            advanceUntilIdle()

            model.ui.value.selected shouldBe setOf("d2", "d3")
        }

    /** A selection dismissed while a bulk trash ran stays dismissed, even when the trash failed. */
    @Test
    fun aSelectionClearedWhileABulkTrashRanStaysCleared() =
        runTest(dispatcher) {
            val gate = CompletableDeferred<Unit>()
            session.apply {
                docLifecycle.trashGate = gate
                docLifecycle.failTrashDocIds = setOf("d1")
            }
            val model = vm()
            trash(model, "d1")
            runCurrent()

            model.clearSelection()
            gate.complete(Unit)
            advanceUntilIdle()

            model.ui.value.selected shouldBe emptySet()
            model.ui.value.selectionMode shouldBe false
        }

    /** A batched bulk action, too, takes only its own documents out of the selection. */
    @Test
    fun aBulkTagLeavesASelectionMadeWhileItRan() =
        runTest(dispatcher) {
            val gate = CompletableDeferred<Unit>()
            session.meta.addTagGate = gate
            val model = vm()
            model.startSelection("d1")
            runCurrent()
            model.bulkAddTag("finance")
            runCurrent()

            model.toggleSelection("d2")
            gate.complete(Unit)
            advanceUntilIdle()

            session.meta.addedTags shouldContainExactly listOf(listOf("d1") to "finance")
            model.ui.value.selected shouldBe setOf("d2")
            model.ui.value.selectionMode shouldBe true
        }

    /** Several failures are counted rather than each explained. */
    @Test
    fun bulkTrashCountsSeveralFailures() =
        runTest(dispatcher) {
            session.docLifecycle.failTrashDocIds = setOf("d1", "d2")
            val model = vm()
            val messages = collecting(model.messages.map { it.text })
            trash(model, "d1", "d2", "d3")
            advanceUntilIdle()

            messages shouldContainExactly
                listOf(
                    uiText(Res.plurals.library_trash_failed, 3, 2, 3),
                    uiText(Res.plurals.library_moved_to_trash, 1, 1),
                )
            model.ui.value.selected shouldBe setOf("d1", "d2")
        }

    @Test
    fun bulkTrashNoSuccessOffersNoUndo() =
        runTest(dispatcher) {
            session.docLifecycle.failTrashDocIds = setOf("d1")
            val model = vm()
            val messages = collecting(model.messages)
            trash(model, "d1")
            advanceUntilIdle()
            messages.filter { it.action != null } shouldBe emptyList()
        }

    @Test
    fun undoTrashRestoresGivenTrashes() =
        runTest(dispatcher) {
            val model = vm()
            model.undoTrash(listOf("d1", "d2").mapNotNull { session.docLifecycle.trashDoc(it) })
            advanceUntilIdle()
            session.docLifecycle.restoredDocs shouldContainExactly listOf("d1", "d2")
        }

    /**
     * The Undo takes back the trashes this action made, not the documents: one restored and trashed
     * again since, here or on another device, stays in the trash.
     */
    @Test
    fun theUndoLeavesADocumentTrashedAgainSince() =
        runTest(dispatcher) {
            val model = vm()
            val messages = collecting(model.messages)
            trash(model, "d1", "d2")
            advanceUntilIdle()

            session.docLifecycle.trashAgain("d1")
            messages
                .single()
                .action
                ?.onPerform
                ?.invoke()
            advanceUntilIdle()

            session.docLifecycle.restoredDocs shouldContainExactly listOf("d2")
        }

    @Test
    fun undoTrashPartialFailureEmitsMessage() =
        runTest(dispatcher) {
            session.docLifecycle.failRestore = { error("path taken") }
            val model = vm()
            val messages = collecting(model.messages.map { it.text })
            model.undoTrash(listOf("d1", "d2").mapNotNull { session.docLifecycle.trashDoc(it) })
            advanceUntilIdle()
            messages shouldContainExactly listOf(uiText(Res.plurals.common_restore_documents_failed, 2, 2, 2))
        }

    @Test
    fun bulkTrashPartialFailureKeepsOnlyFailedIdsSelected() =
        runTest(dispatcher) {
            session.docLifecycle.failTrashDocIds = setOf("d2")
            val model = vm()
            val messages = collecting(model.messages.map { it.text })
            trash(model, "d1", "d2", "d3")
            advanceUntilIdle()
            // Both messages show, in order: why the one failed, then the Undo for what did move.
            messages shouldContainExactly
                listOf(
                    failure(Res.string.detail_trash_failed, "trash failed for d2"),
                    uiText(Res.plurals.library_moved_to_trash, 2, 2),
                )
            // d1 and d3 succeeded; only d2 kept selected for retry.
            session.docLifecycle.trashedDocs shouldContainExactlyInAnyOrder listOf("d1", "d3")
            model.ui.value.selected shouldBe setOf("d2")
            model.ui.value.selectionMode shouldBe true
        }
}
