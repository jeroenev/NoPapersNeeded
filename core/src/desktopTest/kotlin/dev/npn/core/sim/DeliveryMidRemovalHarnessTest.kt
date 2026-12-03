package dev.npn.core.sim

import dev.npn.core.app.ImportOutcome
import dev.npn.core.fs.DeleteAuthority
import dev.npn.core.fs.DeleteGate
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * A delivery armed mid-removal ([SimFaults.Landing]) lands between the app's check of a file and its
 * removal, through the real [DeleteGate]: a harness whose landing never lands, or lands where the
 * library could not spare the file, would prove nothing of the window it is there to reach.
 */
class DeliveryMidRemovalHarnessTest {
    /** A run whose every replica is there from the start, so a test can reach into any of them at its first steps. */
    private fun TestScope.allFromTheStart(afterStep: SyncSimulation.(step: Int) -> Unit): SyncSimulation {
        val config = SimConfig.forSeed(HARNESS_SEED, STEPS).copy(quiesceEvery = STEPS * 2)
        val sync = SyncConfig.forSeed(config).let { it.copy(joinsAt = List(it.replicas) { 0 }) }
        return SyncSimulation(testScheduler, config, afterStep, sync)
    }

    /**
     * A delivery lands between the gate's check of an extra copy and its unlink: the unlink takes
     * another device's file, which fails the run at the delete (#107's shape).
     */
    @Test
    fun aDeliveryLandingBeforeAnUnclaimedDeleteFailsTheRun() =
        runTest {
            val newcomer = SimPdf.bytes("newcomer", "n", SIZE + 1)
            val failure =
                shouldThrow<SimFailure> {
                    allFromTheStart { step ->
                        if (step == 2) {
                            val (fs, path, docId) = extraCopy(this, size = SIZE)
                            fs.faults.arm(SimFaults.Landing(FsMethod.DELETE, newcomer))
                            world.read("the gate's unclaimed delete") {
                                DeleteGate(fs).reap(path, docId, DeleteAuthority.ExtraCopy(EXTRA_COPY))
                            }
                        }
                    }.run()
                }
            failure.message shouldContain "a delete without authority"
            failure.message shouldContain "landed at"
        }

    /**
     * The same delivery before the gate's claim is what the claim takes; checked under its recovery
     * name, it is not the document's, and goes back to its path. A move's claim of a document's only
     * copy is no window the library could spare a file in, and the delivery waits for a removal.
     */
    @Test
    fun aDeliveryLandingBeforeAClaimStaysAndSparesADocumentsOnlyCopy() =
        runTest {
            val newcomer = SimPdf.bytes("newcomer", "n", SIZE + 3)
            val outcomes = ArrayList<Any?>()
            allFromTheStart { step ->
                if (step == 2) {
                    val (fs, path, docId) = extraCopy(this, size = SIZE + 2)
                    fs.faults.arm(SimFaults.Landing(FsMethod.CLAIM, newcomer))
                    world.read("a move's claim of the only copy, then the gate's claimed delete") {
                        fs.externalDelete(EXTRA_COPY)
                        fs.claimDocument(path, MOVED)
                        outcomes += fs.faults.pending.size
                        fs.claimDocument(MOVED, path)
                        fs.externalWriteAtomic(EXTRA_COPY, fs.bytesAt(path)!!)
                        val aside = NpnPaths.Temp.recoveryPath(beside = path, nonce = "harness")
                        val authority = DeleteAuthority.ExtraCopy(EXTRA_COPY)
                        outcomes += DeleteGate(fs).reapClaimed(path, aside, docId, authority)
                        outcomes += fs.bytesAt(path)?.let(::sha256Bytes)
                        outcomes += fs.faults.pending.size
                    }
                }
            }.run()
            outcomes shouldBe listOf(1, false, sha256Bytes(newcomer), 0)
        }

    /**
     * In [sim]'s first replica, a document imported at a path, and the same bytes at [EXTRA_COPY]:
     * the replica's folder, the document's path and its id.
     */
    private fun extraCopy(
        sim: SyncSimulation,
        size: Int,
    ): Triple<InMemoryLibraryFileSystem, String, String> {
        val fs = sim.members[0].fs
        val bytes = SimPdf.bytes("extra copy", "v", size)
        val imported =
            sim.world.read("import") {
                sim.members[0]
                    .replica.session!!
                    .importPdfBytes(bytes, "kept.pdf")
            }
        fs.externalWriteAtomic(EXTRA_COPY, bytes)
        return Triple(fs, (imported as ImportOutcome.Imported).relPath, sha256Bytes(bytes))
    }

    private companion object {
        const val HARNESS_SEED = 3L
        const val STEPS = 20
        const val SIZE = 960
        const val EXTRA_COPY = "extra copy.pdf"
        const val MOVED = "moved.pdf"
    }
}
