package dev.npn.core.sim

import dev.npn.core.app.ImportOutcome
import dev.npn.core.fs.sha256Bytes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * A document one device deletes for good and another imports again, whose new file is gone before it
 * syncs, scripted across replicas: the shape of seed 80000008. The first device, its index rebuilt
 * since, then has the return in its journal and no file, and Verify library there reports the document
 * missing. Whether that is the app's doing depends on who took the new file ([tookOnlyCopy]), not on
 * the delete before the return.
 */
class ReturnedDocumentSimulationTest {
    @Test
    fun aReturnedFileTheUserDeletedIsNotTheAppsLoss() =
        runTest {
            val simulation = returned { path -> fs.externalDelete(path) }
            simulation.run()
            simulation.members.forEach { member ->
                member.fs
                    .allFiles()
                    .values
                    .map(::sha256Bytes) shouldNotContain sha256Bytes(BYTES)
            }
            simulation.members[0]
                .sim.lastVerification!!
                .problems
                .any { it.docId == sha256Bytes(BYTES) } shouldBe true
        }

    @Test
    fun aReturnedFileTheAppDeletedFailsTheRun() =
        runTest {
            val failure =
                shouldThrow<SimFailure> {
                    returned { path ->
                        // Verification is to find this, not the check at the delete itself.
                        fs.deleteAuthority.enabled = false
                        fs.delete(path)
                    }.run()
                }
            failure.message shouldContain
                "missing, which the journal shows but the app took from 'inbox/returned again.pdf'"
        }

    /** The run whose second replica loses the file it imported again to [lose], before it syncs. */
    private fun TestScope.returned(lose: suspend SyncSimulation.Member.(path: String) -> Unit): SyncSimulation {
        val docId = sha256Bytes(BYTES)
        val config = SimConfig.forSeed(SEED, STEPS).copy(quiesceEvery = STEPS * 2)
        val sync =
            SyncConfig.forSeed(config).let {
                it.copy(joinsAt = List(it.replicas) { 0 }, cloud = null, bisync = null, olderBuild = false)
            }
        return SyncSimulation(testScheduler, config, { step ->
            if (step == STEPS) {
                val (deleting, returning) = members[0] to members[1]
                members.forEach { it.fs.faults.disarmAll() }
                deleting.fs.externalWriteAtomic("returning.pdf", BYTES)
                world.advance(SETTLED_MILLIS)
                // Every device's records reach every other, so each records a return in the journal.
                repeat(SYNC_ROUNDS) {
                    members.forEach { member ->
                        world.read("${member.name} rescans") {
                            member.replica.session!!.rescan()
                            member.replica.session!!
                                .keepGate
                                .refresh()
                        }
                    }
                    tool.flush()
                }
                world.read("a delete for good, the file back at its path since the trash") {
                    val lifecycle = deleting.replica.session!!.docLifecycle
                    lifecycle.trashDoc(docId).shouldNotBeNull()
                    deleting.fs.externalWriteAtomic("returning.pdf", BYTES)
                    lifecycle.deleteDocPermanently(docId)
                }
                deleting.fs.losses
                    .recordsOf(docId)
                    .last()
                    .loss shouldBe Loss.APP
                // Its index forgets the document, as in the seed: what is missing is the journal's to tell.
                deleting.sim.dropIndexAndReopen(crash = false)
                tool.flush()
                world.advance(SETTLED_MILLIS)
                world.read("an import again, its file lost at once") {
                    returning.replica.session!!.rescan()
                    val imported = returning.replica.session!!.importPdfBytes(BYTES, "returned again.pdf")
                    returning.lose(imported.shouldBeInstanceOf<ImportOutcome.Imported>().relPath)
                }
            }
        }, sync)
    }

    private companion object {
        val BYTES = SimPdf.bytes("returned and lost", "v", 980)
        const val SEED = 3L
        const val STEPS = 20
        const val SYNC_ROUNDS = 3
        const val SETTLED_MILLIS = 10L * 60L * 1000L
    }
}
