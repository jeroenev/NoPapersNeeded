package dev.npn.core.sync

import dev.npn.core.journal.JournalDocView
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/**
 * What a pass plans for a document deleted for good that an import brought back on this device
 * without a record of it, as while an older build keeps a `doc-undelete` from being written: its row
 * is live and the journal still has it deleted, as every other device does.
 */
class SyncPlannerUnrecordedReturnTest {
    private val docA = "a".repeat(64)
    private val now = 1_000_000_000_000L
    private val dayAgo = now - 24L * 60 * 60 * 1000
    private val trashA = ".npn/trash/a__aaaaaaaa-$dayAgo.pdf"
    private val live = RemoteEntry("a.pdf", SIZE, dayAgo)
    private val trashed = RemoteEntry(trashA, SIZE, dayAgo)

    private fun plan(
        remote: List<RemoteEntry> = emptyList(),
        fileHere: Boolean = true,
        trashFiles: Map<String, Long> = emptyMap(),
    ): SyncPlan {
        val doc =
            LocalDocument(
                docId = docA,
                relPath = "a.pdf",
                size = SIZE,
                trashed = false,
                deleted = false,
                intent = null,
                fileAtRelPath = fileHere,
                trashEntry = trashFiles.keys.firstOrNull(),
            )
        val snapshot =
            LocalSnapshot(
                documents = listOf(doc),
                metadataFiles = emptyMap(),
                trashFiles = trashFiles,
                nowMillis = now,
                trashRetentionMillis = null,
                journal = mapOf(docA to JournalDocView(intendedPath = null, deleted = true, trashed = false)),
            )
        val manifest =
            remote.map {
                val kind = if (it.path == trashA) ManifestKind.TRASH else ManifestKind.DOCUMENT
                ManifestEntry(it.path, kind, it.size, it.mtimeMillis, docA)
            }
        return SyncPlanner(snapshot, RemoteIndex(remote), manifest).plan()
    }

    @Test
    fun itStaysOnThisDevice() {
        val result = plan()
        result.remote.shouldBeEmpty()
        result.conflicts.single().kind shouldBe ConflictKind.KEPT_ON_THIS_DEVICE
    }

    /**
     * Its copy in the remote's trash goes as a deleted document's does: once every device imported
     * it, none has it as a deleted row any more, and the copy would stay for good. A live copy is
     * not this device's to take.
     */
    @Test
    fun itsCopyInTheRemotesTrashGoes() {
        val result = plan(listOf(live, trashed))
        result.remote shouldContainExactly
            listOf(SyncAction.DeleteRemote(docA, trashA, trashed, SyncAction.Replacement.Here(docA, "a.pdf")))
        result.local.shouldBeEmpty()
        result.conflicts.single().kind shouldBe ConflictKind.KEPT_ON_THIS_DEVICE
    }

    @Test
    fun withoutItsFileHereTheRemotesTrashKeepsItsCopy() {
        plan(listOf(live, trashed), fileHere = false).remote.shouldBeEmpty()
    }

    /** This device's own trash entry of it stays here: put up, the next pass would delete it again. */
    @Test
    fun itsTrashEntryHereIsNotPutUp() {
        plan(trashFiles = mapOf(trashA to SIZE)).remote.shouldBeEmpty()
    }

    private companion object {
        const val SIZE = 10L
    }
}
