package dev.npn.core.app

import dev.npn.core.journal.JournalOp
import dev.npn.core.journal.journalObjectEvents
import dev.npn.core.model.SystemProperty
import dev.npn.core.pdf.PdfFixtures
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/** Switching to the inbox workflow marks documents reviewed: once each, never twice. */
class ReviewMigrationTest {
    @Test
    fun aMigrationWithNothingToMarkWritesNoEvent() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.session.rescan()
            rig.session.reviewConfig.markReviewedForMigration(onlyTagged = false)
            val objects = rig.journalObjectCount()

            rig.session.reviewConfig.markReviewedForMigration(onlyTagged = false)

            rig.journalObjectCount() shouldBe objects
        }

    @Test
    fun onlyDocumentsNotYetReviewedAreMarked() =
        appSessionTest { rig ->
            val (a, b) = rig.imported("a.pdf" to "alpha", "b.pdf" to "bravo")
            rig.session.meta.setReviewed(listOf(a), true)

            rig.session.reviewConfig.markReviewedForMigration(onlyTagged = false)

            rig.reviewedEvents() shouldContainExactlyInAnyOrder listOf(a, b)
        }

    @Test
    fun theTaggedMigrationMarksOnlyTaggedDocumentsNotYetReviewed() =
        appSessionTest { rig ->
            val (a, b) = rig.imported("a.pdf" to "alpha", "b.pdf" to "bravo", "c.pdf" to "charlie")
            rig.session.meta.addTag(listOf(a, b), "invoice")
            rig.session.meta.setReviewed(listOf(a), true)

            rig.session.reviewConfig.markReviewedForMigration(onlyTagged = true)

            rig.reviewedEvents() shouldContainExactlyInAnyOrder listOf(a, b)
        }

    /** The documents of every `reviewed` event in the journal, one entry per event. */
    private suspend fun AppSessionRig.reviewedEvents(): List<String?> =
        fs
            .journalObjectEvents()
            .filter { (it.op as? JournalOp.PropSet)?.key == SystemProperty.REVIEWED }
            .map { it.doc }
}
