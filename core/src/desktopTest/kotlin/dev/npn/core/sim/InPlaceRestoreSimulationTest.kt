package dev.npn.core.sim

import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * A restore in place, scripted in the simulation across replicas: the shape of a finding its
 * generator reaches by chance (a scan whose deletions land last, then `RESTORE_IN_PLACE`), here at a
 * step of its own, so it fails the same way every run when the restore takes the library's last copy.
 */
class InPlaceRestoreSimulationTest {
    /**
     * With an older build's marker keeping every keep gate shut, a trash moves its file into
     * `.npn/trash/`. Another device that receives the trash entry and the journal object before the
     * file's deletion (Syncthing applies deletions last) still has the file at its path, with the stat
     * the trash recorded, and its Trash shows the document's file back: a restore there takes that
     * file in place. That file is the copy the sync tool has yet to take away, so the restore must
     * leave the trash's copy: had it removed it, the tool would carry that removal to the trashing
     * device's trash and the deletion of the file to this one, and the document would be live with
     * its bytes nowhere. Kept, the rescan brings it back from the trash once the file goes
     * ([dev.npn.core.index.StrandedTrashCopies]), and every replica ends with the document's file.
     */
    @Test
    fun anInPlaceRestoreOfACopyTheSyncToolIsTakingAwayKeepsTheTrashsCopy() =
        runTest {
            val bytes = SimPdf.bytes("stale in place", "v", BAKED_SIZE + 10)
            val docId = sha256Bytes(bytes)
            val config = SimConfig.forSeed(SEED, STEPS).copy(quiesceEvery = STEPS * 2)
            val sync =
                SyncConfig.forSeed(config).let {
                    it.copy(joinsAt = List(it.replicas) { 0 }, cloud = null, bisync = null, olderBuild = true)
                }
            val simulation =
                SyncSimulation(testScheduler, config, { step ->
                    if (step == STEPS) {
                        val (trashing, restoring) = members[0] to members[1]
                        trashing.fs.externalWriteAtomic("stale.pdf", bytes)
                        world.advance(SETTLED_MILLIS)
                        world.read("${trashing.name} indexes it") { trashing.replica.session!!.rescan() }
                        tool.flush()
                        members.forEach { member ->
                            world.read("${member.name} indexes it, its keep gate shut") {
                                member.replica.session!!.rescan()
                                member.replica.session!!
                                    .keepGate
                                    .refresh()
                                    .shouldBeFalse()
                            }
                        }
                        world.read("${trashing.name} trashes it") {
                            trashing.replica.session!!
                                .docLifecycle
                                .trashDoc(docId)
                                .shouldNotBeNull()
                        }
                        trashing.fs.bytesAt("stale.pdf").shouldBeNull()
                        // The trash entry and the journal object land at once; the deletion later.
                        tool.scanDeletionsLast(trashing.index, holdMillis = SETTLED_MILLIS, immediate = true)
                        restoring.fs.bytesAt("stale.pdf")?.let(::sha256Bytes) shouldBe docId
                        world.read("${restoring.name} sees the trash and restores it in place") {
                            restoring.replica.session!!.rescan()
                            restoring.replica.session!!
                                .docLifecycle
                                .restoreDoc(docId)
                        }
                        restoring.fs
                            .allFiles()
                            .keys
                            .any { it.startsWith("${NpnPaths.TRASH_DIR}/") }
                            .shouldBeTrue()
                    }
                }, sync)
            simulation.run()
            simulation.members.forEach { member ->
                member.fs
                    .allFiles()
                    .filterKeys(NpnPaths::isDocumentPath)
                    .values
                    .any { sha256Bytes(it) == docId }
                    .shouldBeTrue()
            }
        }

    private companion object {
        const val SEED = 3L
        const val STEPS = 20
        const val BAKED_SIZE = 950
        const val SETTLED_MILLIS = 10L * 60L * 1000L
    }
}
