package dev.npn.core.app

import dev.npn.core.fs.FileOperation.Bake
import dev.npn.core.fs.FileOperation.TrashKept
import dev.npn.core.fs.NpnPaths
import dev.npn.core.index.PendingIntents
import dev.npn.core.journal.FileStat
import dev.npn.core.journal.PendingOp
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlin.test.Test

/**
 * What a crash cut short of this device's operations is settled before the next rescan, by what the
 * journal says ([dev.npn.core.fs.DocumentCustody.recover]).
 */
class PendingIntentsTest {
    /** A trash into the keep store whose event stands, cut short before its file left, is finished. */
    @Test
    fun aTrashWhoseEventStoodIsFinished() =
        appSessionTest { rig ->
            val doc = rig.addPdf("a.pdf", "trashed, then the crash")
            val stat = rig.fs.stat("a.pdf").shouldNotBeNull()
            val intents = PendingIntents(rig.deviceDb.pendingOpDao(), rig.clock)
            val id =
                intents.note(
                    TrashKept(doc, "a.pdf", "npn-recovery-1.pdf", stat.size, stat.mtimeMillis, rig.clock.now),
                )
            rig.session.coordinator.commitAndApply(
                listOf(PendingOp.docTrash(doc, "a.pdf", FileStat(stat.size, stat.mtimeMillis))),
            )
            intents.release(id)

            rig.session.rescan()

            rig.exists("a.pdf").shouldBeFalse()
            rig.fs
                .listAllUnder(NpnPaths.KEEP_DIR)
                .mapNotNull { NpnPaths.Keep.parse(it.relPath)?.first } shouldBe listOf(doc)
            intents.open().shouldBeEmpty()
        }

    /** One whose event never stood leaves the file where it is. */
    @Test
    fun aTrashWhoseEventNeverStoodLeavesTheFile() =
        appSessionTest { rig ->
            val doc = rig.addPdf("a.pdf", "never trashed")
            val intents = PendingIntents(rig.deviceDb.pendingOpDao(), rig.clock)
            val stat = rig.fs.stat("a.pdf").shouldNotBeNull()
            intents.release(
                intents.note(
                    TrashKept(doc, "a.pdf", "npn-recovery-1.pdf", stat.size, stat.mtimeMillis, rig.clock.now),
                ),
            )

            rig.session.rescan()

            rig.exists("a.pdf").shouldBeTrue()
            intents.open().shouldBeEmpty()
        }

    /** A bake cut short with its original aside and no relink gets the original back at its path. */
    @Test
    fun aBakeWithoutItsRelinkGetsItsOriginalBack() =
        appSessionTest { rig ->
            val doc = rig.addPdf("b.pdf", "baked, then the crash")
            val intents = PendingIntents(rig.deviceDb.pendingOpDao(), rig.clock)
            val id = intents.note(Bake(doc, "b.pdf", "npn-recovery-2.pdf", baked = "f".repeat(64)))
            rig.fs.move("b.pdf", "npn-recovery-2.pdf")
            intents.release(id)

            rig.session.rescan()

            rig.docId("b.pdf") shouldBe doc
            rig.exists("npn-recovery-2.pdf").shouldBeFalse()
            intents.open().shouldBeEmpty()
        }
}
