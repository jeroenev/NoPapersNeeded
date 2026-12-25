package dev.npn.core.sim

import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.journal.Hlc
import dev.npn.core.journal.JournalCodec
import dev.npn.core.journal.JournalEvent
import dev.npn.core.journal.JournalEventVersions
import dev.npn.core.journal.JournalOp
import dev.npn.core.journal.JournalPaths
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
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
                val returned = SimDeleteAuthority { objects }.undeletedElsewhere(doc) { it.toList() in own }
                returned shouldBe undelete.hlc.takeIf { row.elsewhere }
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

    /**
     * Seed 80000008: with the bytes held nowhere, the app's delete from before the return is the reason
     * only when nothing else accounts for the file the return brought: another process that took it is
     * the reason itself, and the app taking the library's last copy, on whichever device, is a finding,
     * also when another process took a copy as well.
     */
    @Test
    fun whatTookTheReturnedFileIsJudgedRatherThanTheDeleteBeforeTheReturn() =
        runTest {
            val bytes = "the document".encodeToByteArray()
            val docId = sha256Bytes(bytes)

            fun loss(
                loss: Loss,
                at: Long = 3,
                lastAnywhere: Boolean = true,
            ) = LossAt(at, loss, "returned.pdf", lastHere = true, lastAnywhere = lastAnywhere)

            suspend fun blamed(vararg elsewhere: LossAt): String? {
                val fs = InMemoryLibraryFileSystem({ 0 })
                fs.externalWriteAtomic("doc.pdf", bytes)
                listOf(delete, undelete).map { encoded(it.copy(doc = docId)) }.forEach {
                    fs.externalWriteAtomic(JournalPaths.objectPath(sha256Bytes(it)), it)
                }
                fs.delete("doc.pdf")
                fs.losses.inLibrary = { hash -> fs.losses.recordsOf(hash) + elsewhere }
                return fs.tookOnlyCopy(docId)?.path
            }

            blamed(loss(Loss.OUTSIDE)) shouldBe null
            blamed(loss(Loss.APP)) shouldBe "returned.pdf"
            blamed(loss(Loss.APP), loss(Loss.OUTSIDE, at = 4)) shouldBe "returned.pdf"
            blamed() shouldBe "doc.pdf"
            blamed(loss(Loss.SYNC)) shouldBe "doc.pdf"
            blamed(loss(Loss.OUTSIDE, at = 1)) shouldBe "doc.pdf"
            blamed(loss(Loss.OUTSIDE, lastAnywhere = false)) shouldBe "doc.pdf"
        }

    /**
     * Seed 6244535: the app deletes a bake's stale temporary file while the document's own file holds
     * the same bytes, and the sync tool is about to replace that file. The app cannot see that, so the
     * delete needs no fact; it does when no other device holds the bytes, or when the file at the
     * document's path was another one all along. The loss is on record either way.
     */
    @Test
    fun aSpareBakeGoesWithNoFactWhileTheBytesAreHeldElsewhere() =
        runTest {
            suspend fun violations(
                documentHolds: ByteArray,
                elsewhere: Boolean,
            ): Int {
                val fs = InMemoryLibraryFileSystem({ 0 })
                val relink = encoded(event(at = 1, JournalOp.Relink(sha256Bytes(BAKED))))
                fs.externalWriteAtomic(JournalPaths.objectPath(sha256Bytes(relink)), relink)
                fs.externalWriteAtomic("doc.pdf", documentHolds)
                fs.externalWriteAtomic(NpnPaths.Temp.bakePath("doc.pdf"), BAKED)
                fs.heldElsewhere = { hash, _ -> elsewhere && hash == sha256Bytes(BAKED) }
                fs.syncPending = TakingAway("doc.pdf")
                fs.readBytes(JournalPaths.objectPath(sha256Bytes(relink)))
                fs.delete(NpnPaths.Temp.bakePath("doc.pdf"))
                val loss = fs.losses.recordsOf(sha256Bytes(BAKED)).single()
                loss.lastHere shouldBe true
                loss.lastAnywhere shouldBe !elsewhere
                return fs.deleteAuthority.violations.size
            }

            violations(documentHolds = BAKED, elsewhere = true) shouldBe 0
            violations(documentHolds = BAKED, elsewhere = false) shouldBe 1
            violations(documentHolds = "another file".encodeToByteArray(), elsewhere = true) shouldBe 1
        }

    /**
     * Seed 79000282: a failed bake deletes its own output just after another device's bake of the
     * document, with the same bytes, had its relink land here, which the app reads only once it asked
     * for the delete. Read earlier, before the app looks at the file or after, or with the bytes held
     * nowhere else, or for a relink of its own, the delete needs a fact.
     */
    @Test
    fun aFailedBakesOutputGoesWhileAnotherDevicesRelinkOfItIsUnread() =
        runTest {
            suspend fun violations(
                readBefore: Boolean = false,
                readAfter: Boolean = false,
                elsewhere: Boolean = true,
                own: Boolean = false,
            ): Int {
                val fs = InMemoryLibraryFileSystem({ 0 })
                val temp = NpnPaths.Temp.bakePath("doc.pdf")
                fs.writeBytesOnce(temp, BAKED)
                val relink = encoded(event(at = 1, JournalOp.Relink(sha256Bytes(BAKED))))
                val relinkPath = JournalPaths.objectPath(sha256Bytes(relink))
                if (own) {
                    val staged = "${NpnPaths.parentDir(relinkPath)}/staged.tmp"
                    fs.writeBytesOnce(staged, relink)
                    fs.publishVerifiedObjectOnce(staged, relinkPath, sha256Bytes(relink))
                } else {
                    fs.externalWriteAtomic(relinkPath, relink)
                }
                if (readBefore) fs.readBytes(relinkPath)
                fs.sha256(temp)
                if (readAfter) fs.readBytes(relinkPath)
                fs.heldElsewhere = { hash, _ -> elsewhere && hash == sha256Bytes(BAKED) }
                fs.faults.arm(SimFaults.Stall(FsMethod.DELETE, temp, millis = 5))
                val deleting = launch { fs.delete(temp) }
                runCurrent()
                fs.readBytes(relinkPath)
                deleting.join()
                return fs.deleteAuthority.violations.size
            }

            violations() shouldBe 0
            violations(readBefore = true) shouldBe 1
            violations(readAfter = true) shouldBe 1
            violations(elsewhere = false) shouldBe 1
            violations(own = true) shouldBe 1
        }

    private fun encoded(event: JournalEvent) = JournalCodec.encodeLines(listOf(event)).encodeToByteArray()

    private class Row(
        val name: String,
        val events: List<JournalEvent>,
        val own: List<JournalEvent>,
        val elsewhere: Boolean,
    )

    /** A sync tool about to take the file at [taken] away. */
    private class TakingAway(
        private val taken: String,
    ) : SyncPending {
        override fun removing(path: String) = path == taken

        override fun bringing(
            hash: String,
            except: String,
        ) = false
    }

    private companion object {
        val BAKED = "the baked document".encodeToByteArray()
    }
}
