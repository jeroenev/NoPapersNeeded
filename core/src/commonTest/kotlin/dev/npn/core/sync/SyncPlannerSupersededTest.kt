package dev.npn.core.sync

import dev.npn.core.journal.JournalDocView
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import kotlin.test.Test

/**
 * When the remote's copy of a document a relink superseded goes: only for a successor whose file is
 * there, on the remote or in this library, or that was deleted for good. A document can be linked to
 * one whose file is lost since, and the old copy may then be the last of the document.
 */
class SyncPlannerSupersededTest {
    private val docA = "a".repeat(64)
    private val docB = "b".repeat(64)
    private val now = 1_000_000_000_000L
    private val trashB = ".npn/trash/b__bbbbbbbb-$now.pdf"
    private val old = RemoteEntry("a.pdf", SIZE, now)

    /** A pass on a library whose journal has a linked to b, and whose remote holds a's copy. */
    private fun plan(
        successor: LocalDocument? = null,
        remote: List<RemoteEntry> = emptyList(),
        deleted: Boolean = false,
        trashed: Boolean = false,
    ): SyncPlan {
        val snapshot =
            LocalSnapshot(
                documents = listOfNotNull(successor),
                metadataFiles = emptyMap(),
                trashFiles = listOfNotNull(successor?.trashEntry).associateWith { SIZE },
                nowMillis = now,
                trashRetentionMillis = null,
                journal =
                    mapOf(
                        docA to JournalDocView(null, deleted = false, trashed = false, supersededBy = docB),
                        docB to JournalDocView(null, deleted = deleted, trashed = trashed),
                    ),
            )
        val manifest =
            listOf(ManifestEntry(old.path, ManifestKind.DOCUMENT, old.size, old.mtimeMillis, docA)) +
                remote.map {
                    val kind = if (it.path == trashB) ManifestKind.TRASH else ManifestKind.DOCUMENT
                    ManifestEntry(it.path, kind, it.size, it.mtimeMillis, docB)
                }
        return SyncPlanner(snapshot, RemoteIndex(remote + old), manifest).plan()
    }

    private fun successor(
        fileHere: Boolean = false,
        trashed: Boolean = false,
        trashEntry: String? = null,
    ) = LocalDocument(
        docId = docB,
        relPath = "b.pdf",
        size = SIZE,
        trashed = trashed,
        deleted = false,
        intent = null,
        fileAtRelPath = fileHere,
        trashEntry = trashEntry,
    )

    @Test
    fun itStaysWhileTheSuccessorsFileIsNowhere() {
        plan(successor()).remote.shouldBeEmpty()
        plan().remote.shouldBeEmpty()
        plan(successor(trashed = true), trashed = true).remote.shouldBeEmpty()
    }

    @Test
    fun itGoesForTheSuccessorsFileHereWhichIsVerifiedFirst() {
        plan(successor(fileHere = true)).remote shouldContainExactly
            listOf(
                SyncAction.DeleteRemote(docA, "a.pdf", old, SyncAction.LocalCopy(docB, "b.pdf")),
                SyncAction.UploadDocument(docB, "b.pdf", "b.pdf"),
            )
    }

    @Test
    fun itGoesForTheSuccessorsFileInTheTrashHere() {
        plan(successor(trashed = true, trashEntry = trashB), trashed = true).remote shouldContain
            SyncAction.DeleteRemote(docA, "a.pdf", old, SyncAction.LocalCopy(docB, trashB))
    }

    @Test
    fun itGoesForACopyOfTheSuccessorOnTheRemote() {
        val gone = SyncAction.DeleteRemote(docA, "a.pdf", old)
        plan(remote = listOf(RemoteEntry("b.pdf", SIZE, now))).remote shouldContainExactly listOf(gone)
        plan(remote = listOf(RemoteEntry(trashB, SIZE, now)), trashed = true).remote shouldContainExactly listOf(gone)
    }

    /** The user deleted the document, its older version with it. */
    @Test
    fun itGoesWithASuccessorDeletedForGood() {
        plan(deleted = true).remote shouldContainExactly listOf(SyncAction.DeleteRemote(docA, "a.pdf", old))
    }

    private companion object {
        const val SIZE = 10L
    }
}
