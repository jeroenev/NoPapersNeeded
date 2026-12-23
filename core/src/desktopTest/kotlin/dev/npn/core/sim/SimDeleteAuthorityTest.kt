package dev.npn.core.sim

import dev.npn.core.fs.sha256Bytes
import dev.npn.core.journal.Hlc
import dev.npn.core.journal.JournalCodec
import dev.npn.core.journal.JournalEvent
import dev.npn.core.journal.JournalEventVersions
import dev.npn.core.journal.JournalOp
import dev.npn.core.journal.JournalPaths
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class SimDeleteAuthorityTest {
    private val doc = "d".repeat(64)
    private val delete = event(at = 1, JournalOp.DocDelete)
    private val undelete = event(at = 2, JournalOp.DocUndelete)

    private fun event(
        at: Long,
        op: JournalOp,
    ) = JournalEvent(
        JournalEventVersions.CANONICAL,
        hlc = Hlc(at, 0, "actor-$at"),
        dev = "actor-$at",
        seq = 1,
        doc = doc,
        op = op,
    )

    /** Seed 12230281: another device's import of a deleted document, its event here before its file. */
    @Test
    fun aReturnIsElsewheresOnlyWhenAnotherDevicePublishedTheWinningEvent() {
        val rows =
            listOf(
                Row("another device's return", listOf(delete, undelete), own = listOf(delete), elsewhere = true),
                Row("this device's own return", listOf(delete, undelete), own = listOf(delete, undelete), false),
                Row(
                    "deleted again since",
                    listOf(delete, undelete, event(3, JournalOp.DocDelete)),
                    listOf(delete),
                    false,
                ),
                Row(
                    "another device's restore from the trash, which needs no file there",
                    listOf(event(1, JournalOp.DocTrash("doc.pdf")), event(2, JournalOp.DocRestore)),
                    emptyList(),
                    false,
                ),
                Row("never returned", emptyList(), emptyList(), false),
            )
        for (row in rows) {
            withClue(row.name) {
                val objects = row.events.associate { "object-${it.dev}" to encoded(it) }
                val own = row.own.map { encoded(it).toList() }
                SimDeleteAuthority { objects }.undeletedElsewhere(doc) { it.toList() in own } shouldBe row.elsewhere
            }
        }
    }

    /** The return excuses the app's removal while its file can still come, not once no copy is left. */
    @Test
    fun aReturnExcusesTheRemovalOnlyWhileTheBytesAreHeldElsewhere() =
        runTest {
            val bytes = "the document".encodeToByteArray()
            val docId = sha256Bytes(bytes)
            val fs = InMemoryLibraryFileSystem({ 0 })
            fs.externalWriteAtomic("doc.pdf", bytes)
            listOf(delete, undelete).map { encoded(it.copy(doc = docId)) }.forEach {
                fs.externalWriteAtomic(JournalPaths.objectPath(sha256Bytes(it)), it)
            }
            fs.delete("doc.pdf")

            fs.heldElsewhere = { hash, _ -> hash == docId }
            fs.tookOnlyCopy(docId) shouldBe null
            fs.heldElsewhere = { _, _ -> false }
            fs.tookOnlyCopy(docId)?.path shouldBe "doc.pdf"
        }

    private fun encoded(event: JournalEvent) = JournalCodec.encodeLines(listOf(event)).encodeToByteArray()

    private class Row(
        val name: String,
        val events: List<JournalEvent>,
        val own: List<JournalEvent>,
        val elsewhere: Boolean,
    )
}
