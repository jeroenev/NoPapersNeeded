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
 *
 * The link such a document falls back to may itself lead to one whose file is lost. Its copy in the
 * cloud is then the last of it, and stays: the check that finds it gone is [SimRemote.violations].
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

    @Test
    fun aDocumentLinkedToALostOneKeepsItsLastCopyInTheCloud() =
        runTest {
            val (a, b, lost) =
                listOf("a", "b", "lost").mapIndexed { i, name ->
                    SimPdf.bytes(
                        "chain $name",
                        "v",
                        SIZE + i,
                    )
                }
            val (docA, docB) = sha256Bytes(a) to sha256Bytes(b)
            val config = SimConfig.forSeed(SEED, STEPS).copy(quiesceEvery = STEPS * 2)
            val reliable = CloudOptions(caseInsensitive = false, reportsHashes = false, failPercent = 0)
            val sync =
                SyncConfig.forSeed(config).let {
                    it.copy(joinsAt = List(it.replicas) { 0 }, cloud = reliable, bisync = null, olderBuild = false)
                }
            val simulation =
                SyncSimulation(testScheduler, config, { step ->
                    if (step == STEPS) {
                        fun SyncSimulation.Member.syncOnce() {
                            sim.letThrough()
                            world.read("$name syncs") {
                                replica.session!!.rescan()
                                replica.session!!.sync.syncNow()
                            }
                        }
                        val (first, second) = members
                        members.forEach { it.fs.faults.disarmAll() }
                        first.fs.externalWriteAtomic("a.pdf", a)
                        first.fs.externalWriteAtomic("b.pdf", b)
                        world.advance(SETTLED_MILLIS)
                        repeat(SYNC_ROUNDS) { members.forEach { member -> member.syncOnce() } }
                        remote!!.holds(docA).shouldBeTrue()

                        // Every device loses its files before it syncs again; the cloud has the only copies.
                        members.forEach { member ->
                            member.fs.externalDelete("a.pdf")
                            member.fs.externalDelete("b.pdf")
                        }
                        world.read("${first.name} links a to a document lost since, and b to a") {
                            val session = first.replica.session!!
                            first.fs.externalWriteAtomic("lost.pdf", lost)
                            session.rescan()
                            session.maintenance.applyRelink(docA, sha256Bytes(lost))
                            first.fs.externalDelete("lost.pdf")
                            session.rescan()
                            session.maintenance.applyRelink(docB, docA)
                        }
                        world.advance(1)
                        world.read("${second.name} links a to b") {
                            second.replica.session!!.rescan()
                            second.replica.session!!
                                .maintenance
                                .applyRelink(docA, docB)
                        }
                        repeat(SYNC_ROUNDS) { members.forEach { member -> member.syncOnce() } }
                    }
                }, sync)
            simulation.run()
            simulation.remote!!.holds(docA).shouldBeTrue()
        }

    private companion object {
        const val SEED = 3L
        const val STEPS = 20
        const val SIZE = 970
        const val SYNC_ROUNDS = 3
        const val SETTLED_MILLIS = 10L * 60L * 1000L
    }
}
