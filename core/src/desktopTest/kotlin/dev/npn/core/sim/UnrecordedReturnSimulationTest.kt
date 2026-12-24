package dev.npn.core.sim

import dev.npn.core.app.ImportOutcome
import dev.npn.core.fs.sha256Bytes
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * A document deleted for good that every device imports again while an older build in the library
 * keeps its return out of the journal, scripted across cloud replicas: the shape of a finding the
 * generator reaches by chance (seeds 53000257, 54000146, 54000185). To the journal the document stays
 * deleted for good, and each device keeps the one it imported; none has it as a deleted row any
 * more, so what the cloud's trash still holds of it is for the devices that show it to delete.
 * Nothing did, and a device even put its own trash entry up again: a copy that the app neither
 * shows nor purges. The check across the replicas that finds it is [liveInRemoteTrash].
 */
class UnrecordedReturnSimulationTest {
    @Test
    fun aDocumentEveryDeviceBroughtBackUnrecordedLeavesNoCopyInTheCloudsTrash() =
        runTest {
            val bytes = SimPdf.bytes("back unrecorded", "v", SIZE)
            val docId = sha256Bytes(bytes)
            val config = SimConfig.forSeed(SEED, STEPS).copy(quiesceEvery = STEPS * 2)
            val sync =
                SyncConfig.forSeed(config).let {
                    it.copy(joinsAt = List(it.replicas) { 0 }, cloud = RELIABLE, bisync = null, olderBuild = true)
                }
            val simulation =
                SyncSimulation(testScheduler, config, { step ->
                    if (step == STEPS) {
                        fun syncAll() =
                            repeat(SYNC_ROUNDS) {
                                members.forEach { member ->
                                    member.sim.letThrough()
                                    world.read("${member.name} syncs") { member.syncOnce() }
                                }
                            }
                        members.forEach { it.fs.faults.disarmAll() }
                        members[0].fs.externalWriteAtomic("returning.pdf", bytes)
                        world.advance(SETTLED_MILLIS)
                        syncAll()
                        world.read("a trash") {
                            members[0]
                                .replica.session!!
                                .docLifecycle
                                .trashDoc(docId)
                                .shouldNotBeNull()
                        }
                        syncAll()
                        remote!!.trashHashes().values shouldContain docId

                        world.read("a delete for good") {
                            members[0]
                                .replica.session!!
                                .docLifecycle
                                .deleteDocPermanently(docId)
                        }
                        // Each device learns of the delete in a pass, and its user imports the
                        // document again before its next one.
                        members.forEach { member ->
                            world.read("${member.name} imports it again") {
                                if (member !== members[0]) member.syncOnce()
                                member.replica.session!!
                                    .importPdfBytes(bytes, "returning.pdf")
                                    .shouldBeInstanceOf<ImportOutcome.Imported>()
                                member.syncOnce()
                            }
                        }
                    }
                }, sync)
            simulation.run()
            simulation.remote!!
                .trashHashes()
                .values
                .filter { it == docId }
                .shouldBeEmpty()
            simulation.members.forEach { member ->
                member.fs
                    .allFiles()
                    .values
                    .map(::sha256Bytes) shouldContain docId
            }
        }

    private suspend fun SyncSimulation.Member.syncOnce() {
        replica.session!!.rescan()
        replica.session!!.sync.syncNow()
    }

    private companion object {
        const val SEED = 3L
        const val STEPS = 20
        const val SIZE = 960
        const val SYNC_ROUNDS = 2
        const val SETTLED_MILLIS = 10L * 60L * 1000L
        val RELIABLE = CloudOptions(caseInsensitive = false, reportsHashes = false, failPercent = 0)
    }
}
