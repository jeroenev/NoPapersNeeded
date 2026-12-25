package dev.npn.core.app

import dev.npn.core.model.FieldKeys
import dev.npn.core.util.NpnLog
import dev.npn.core.util.RecordingLog
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** [DocumentRepository.successorOf]: what an open document's page goes on with once its file is rewritten. */
class SuccessorTest {
    private suspend fun AppSessionRig.baked(docId: String): String {
        session.content.bakeInPlace(docId) shouldBe BakeOutcome.Baked
        return docId("a.pdf").also { it shouldNotBe docId }
    }

    @Test
    fun aBakedDocumentLeadsToTheOneItBecameThroughEveryBake() =
        appSessionTest { rig ->
            val first = rig.addPdf("a.pdf", "alpha")
            rig.session.documents.successorOf(first) shouldBe null

            val second = rig.baked(first)
            rig.session.documents.successorOf(first) shouldBe second
            // Another change, so that the second bake makes other bytes.
            rig.session.meta.setField(second, FieldKeys.TITLE, "Water bill")
            val third = rig.baked(second)

            rig.session.documents.successorOf(first) shouldBe third
            rig.session.documents.successorOf(second) shouldBe third
            rig.session.documents.successorOf(third) shouldBe null
        }

    @Test
    fun aBakedDocumentInTheTrashIsNoSuccessorUntilItIsRestored() =
        appSessionTest { rig ->
            val before = rig.addPdf("a.pdf", "alpha")
            val after = rig.baked(before)

            rig.session.docLifecycle.trashDoc(after)
            rig.session.documents.successorOf(before) shouldBe null

            rig.session.docLifecycle.restoreDoc(after)
            rig.session.documents.successorOf(before) shouldBe after
        }

    @Test
    fun aTrashedDocumentNothingReplacedHasNoSuccessor() =
        appSessionTest { rig ->
            val docId = rig.addPdf("a.pdf", "alpha")
            rig.session.docLifecycle.trashDoc(docId)
            rig.session.documents.successorOf(docId) shouldBe null
        }

    /**
     * A bake on another device supersedes the document here as one made here does. What was written to
     * the old id before the page moved on, by an editor left as it did, shows on the new one.
     */
    @Test
    fun aBakeOnAnotherDeviceLeadsToItsDocumentHere() =
        appSessionTest { rig ->
            val before = rig.addPdf("a.pdf", "alpha")
            val (second, db) = rig.secondSession(backgroundScope)
            second.rescan()
            db.documentDao().getByDocId(before)?.deleted shouldBe false

            val after = rig.baked(before)
            second.rescan()

            db.documentDao().getByDocId(before)?.deleted shouldBe true
            second.documents.successorOf(before) shouldBe after
            second.meta.applyEdits(listOf(before), addTags = listOf("late"), fields = mapOf(FieldKeys.TITLE to "Late"))
            db.documentFieldDao().valuesOf(after)[FieldKeys.TITLE] shouldBe "Late"
            db.tagDao().tagsForDocument(after) shouldContain "late"
        }

    /**
     * The open page asks this in a flow nothing catches for, so a throw would end the app. Here a
     * failed rescan dropped the journal's state, and the index it is read from again is closed, as when
     * the library closes under the page.
     */
    @Test
    fun aJournalThatCannotBeReadIsLoggedAndLeadsNowhere() =
        runTest {
            val log = RecordingLog()
            AppSessionRig.create(backgroundScope, log = log).use { rig ->
                val before = rig.addPdf("a.pdf", "alpha")
                val after = rig.baked(before)
                rig.blockMetadataWrites()
                rig.session.documents.successorOf(before) shouldBe after

                assertFailsWith<IllegalStateException> { rig.session.rescan() }
                rig.db.close()

                rig.session.documents.successorOf(before) shouldBe null
                val logged = log.entries.single { it.message == "Following the relinks of $before failed" }
                logged.level shouldBe NpnLog.Level.WARN
                logged.error.shouldNotBeNull()
            }
        }
}
