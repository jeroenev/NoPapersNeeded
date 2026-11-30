package dev.npn.core.sim

import dev.npn.core.fs.sha256Bytes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * What a folder counts as a copy of a document's bytes while the sync tool is carrying a change to
 * it ([SyncPending]): the last-copy check judges the app by the copies it could know of.
 */
class SyncPendingCopiesTest {
    /**
     * A file the sync tool is about to take away keeps nothing when another device's app took it there
     * (its trash's move, a rename): that device's journal tells of the change. The app here deleting
     * its other copy of the bytes then takes the folder's last one, and fails the run.
     */
    @Test
    fun theAppDeletingACopyWhileAnotherAppsDeletionOfTheOtherIsUnderWayFailsTheRun() =
        runTest {
            val failure =
                shouldThrow<SimFailure> {
                    copyGoesWhileItsTwinIsTakenAway { fs, path -> world.read("delete as the app") { fs.delete(path) } }
                }
            failure.message shouldContain "a delete without authority"
            failure.message shouldContain "'extra.pdf'"
        }

    /**
     * Nor does one another process took away there (a user saving over it, seed 1248221): nothing in
     * any journal tells the app here of that, and its file still counts as the copy it holds.
     */
    @Test
    fun theAppDeletingACopyWhileAnotherProcesssChangeOfTheOtherIsUnderWayIsNoFinding() =
        runTest {
            copyGoesWhileItsTwinIsTakenAway { fs, path ->
                fs.externalWriteAtomic(path, SimPdf.bytes("saved over", "v", BAKED_SIZE + 7))
            }
        }

    /**
     * Both replicas hold `twin.pdf`; [takeAway] changes it on the first, which the sync tool scans and
     * has yet to deliver, and the app on the second then deletes its `extra.pdf` of the same bytes.
     */
    private fun TestScope.copyGoesWhileItsTwinIsTakenAway(
        takeAway: SyncSimulation.(InMemoryLibraryFileSystem, String) -> Unit,
    ) {
        val config = SimConfig.forSeed(SEED, STEPS).copy(quiesceEvery = STEPS * 2)
        val sync =
            SyncConfig.forSeed(config).let {
                it.copy(joinsAt = List(it.replicas) { 0 }, cloud = null, bisync = null)
            }
        SyncSimulation(testScheduler, config, { step ->
            if (step == 2) {
                val bytes = SimPdf.bytes("twin", "v", BAKED_SIZE + 6)
                val (there, here) = members[0].fs to members[1].fs
                there.externalWriteAtomic("twin.pdf", bytes)
                tool.flush()
                here.bytesAt("twin.pdf")?.let(::sha256Bytes) shouldBe sha256Bytes(bytes)
                world.read("a copy the app makes") { here.writeBytesOnce("extra.pdf", bytes) }
                there.deleteAuthority.enabled = false
                takeAway(there, "twin.pdf")
                tool.scan(members[0].index)
                here.bytesAt("twin.pdf")?.let(::sha256Bytes) shouldBe sha256Bytes(bytes)
                world.read("delete the copy as the app") { here.delete("extra.pdf") }
            }
        }, sync).run()
    }

    private companion object {
        const val BAKED_SIZE = 950
        const val SEED = 3L
        const val STEPS = 20
    }
}
