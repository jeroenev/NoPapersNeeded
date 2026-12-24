package dev.npn.core.sim

import dev.npn.core.app.BakeOutcome
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.journal.JournalFolder
import dev.npn.core.journal.JournalPath
import dev.npn.core.journal.JournalPaths
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * Two devices that each link a document missing there to one missing on the other, scripted across
 * replicas: the shape of a finding the generator reaches by chance (seed 53000226). One device
 * links b to a and bakes a; the other, which has not heard of either, misses a and links it to b.
 * Once their journals meet, the latest links lead round in a circle, and a stood for itself again: a
 * document shown with no file, its bytes in the keep store only, and the baked file without a's
 * metadata. The check across the replicas that finds it is [strandedInTrash].
 */
class RelinkLoopSimulationTest {
    @Test
    fun aBakedDocumentLinkedAwayInALoopStaysTheBakedOne() =
        runTest {
            val a = SimPdf.bytes("loop a", "v", SIZE)
            val b = SimPdf.bytes("loop b", "v", SIZE + 1)
            val (docA, docB) = sha256Bytes(a) to sha256Bytes(b)
            val config = SimConfig.forSeed(SEED, STEPS).copy(quiesceEvery = STEPS * 2)
            val sync =
                SyncConfig.forSeed(config).let {
                    it.copy(joinsAt = List(it.replicas) { 0 }, cloud = null, bisync = null, olderBuild = false)
                }
            val simulation =
                SyncSimulation(testScheduler, config, { step ->
                    if (step == STEPS) {
                        val (baking, linking) = members[0] to members[1]
                        members.forEach { it.fs.faults.disarmAll() }
                        baking.fs.externalWriteAtomic("a.pdf", a)
                        baking.fs.externalWriteAtomic("b.pdf", b)
                        world.advance(SETTLED_MILLIS)
                        repeat(SYNC_ROUNDS) {
                            members.forEach { member ->
                                world.read("${member.name} rescans") { member.replica.session!!.rescan() }
                            }
                            tool.flush()
                        }
                        world.read("${baking.name} links b to a and bakes a") {
                            val session = baking.replica.session!!
                            session.keepGate.refresh().shouldBeTrue()
                            baking.fs.externalDelete("b.pdf")
                            session.rescan()
                            session.maintenance.applyRelink(docB, docA)
                            session.content.bakeInPlace(docA) shouldBe BakeOutcome.Baked
                        }
                        world.advance(1)
                        world.read("${linking.name} links a to b") {
                            linking.fs.externalDelete("a.pdf")
                            linking.replica.session!!.rescan()
                            linking.replica.session!!
                                .maintenance
                                .applyRelink(docA, docB)
                        }
                    }
                }, sync)
            simulation.run()
            simulation.members.forEach { member ->
                val files = member.fs.allFiles()
                val events =
                    files
                        .filterKeys {
                            JournalPaths.classify(
                                it,
                            ) is JournalPath.ObjectV2
                        }.values
                        .flatMap(::journalEventsIn)
                JournalFolder.fold(events).resolveDocId(docA) shouldBe sha256Bytes(files.getValue("a.pdf"))
            }
        }

    private companion object {
        const val SEED = 3L
        const val STEPS = 20
        const val SIZE = 970
        const val SYNC_ROUNDS = 3
        const val SETTLED_MILLIS = 10L * 60L * 1000L
    }
}
