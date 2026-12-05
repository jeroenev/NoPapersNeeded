package dev.npn.core.sim

import dev.npn.core.app.ImportOutcome
import dev.npn.core.app.LibrarySessionImpl
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * A document brought back in place, scripted in the simulation across replicas: the shape of a
 * finding its generator reaches by chance (a scan whose deletions land last, then `RESTORE_IN_PLACE`
 * or an import of a trashed document's bytes), here at a step of its own, so it fails the same way
 * every run when the return takes the library's last copy.
 *
 * With an older build's marker keeping every keep gate shut, a trash moves its file into
 * `.npn/trash/`. Another device that receives the trash entry and the journal object before the
 * file's deletion (Syncthing applies deletions last) still has the file at its path, with the stat
 * the trash recorded, and its Trash shows the document's file back: a restore, or an import of the
 * same bytes, takes that file in place. That file is the copy the sync tool has yet to take away, so
 * the return must leave the trash's copy: had it removed it, the tool would carry that removal to the
 * trashing device's trash and the deletion of the file to this one, and the document would be live
 * with its bytes nowhere. Kept, the rescan brings it back from the trash once the file goes
 * ([dev.npn.core.index.StrandedTrashCopies]), and every replica ends with the document's file.
 */
class InPlaceRestoreSimulationTest {
    @Test
    fun anInPlaceRestoreOfACopyTheSyncToolIsTakingAwayKeepsTheTrashsCopy() =
        runTest {
            bringBackWhileTheTrashsDeletionWaits(testScheduler, "stale in place") { session, docId ->
                session.docLifecycle.restoreDoc(docId)
            }
        }

    /** The same through an import of the document's bytes (seed 1248230), as from the watched folder. */
    @Test
    fun anImportBringingBackACopyTheSyncToolIsTakingAwayKeepsTheTrashsCopy() =
        runTest {
            bringBackWhileTheTrashsDeletionWaits(testScheduler, "imported in place") { session, docId ->
                session.importPdfBytes(SimPdf.bytes("imported in place", "v", BAKED_SIZE + 10), "stale.pdf") shouldBe
                    ImportOutcome.Imported(docId, "stale.pdf")
            }
        }

    /**
     * Trash a document of the bytes [content] makes on one replica, deliver its trash to the other
     * with the file's deletion held back, and there [bringBack] the document, its file still in place;
     * then run to the end and check every replica has the document's file.
     */
    private fun bringBackWhileTheTrashsDeletionWaits(
        scheduler: TestCoroutineScheduler,
        content: String,
        bringBack: suspend (session: LibrarySessionImpl, docId: String) -> Unit,
    ) {
        val bytes = SimPdf.bytes(content, "v", BAKED_SIZE + 10)
        val docId = sha256Bytes(bytes)
        val config = SimConfig.forSeed(SEED, STEPS).copy(quiesceEvery = STEPS * 2)
        val sync =
            SyncConfig.forSeed(config).let {
                it.copy(joinsAt = List(it.replicas) { 0 }, cloud = null, bisync = null, olderBuild = true)
            }
        val simulation =
            SyncSimulation(scheduler, config, { step ->
                if (step == STEPS) {
                    val (trashing, returning) = members[0] to members[1]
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
                    returning.fs.bytesAt("stale.pdf")?.let(::sha256Bytes) shouldBe docId
                    world.read("${returning.name} sees the trash and brings it back in place") {
                        returning.replica.session!!.rescan()
                        bringBack(returning.replica.session!!, docId)
                    }
                    returning.fs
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
