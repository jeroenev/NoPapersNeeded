package dev.npn.core.sim

import dev.npn.core.app.BakeOutcome
import dev.npn.core.app.LibrarySessionImpl
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.index.AckRecord
import dev.npn.core.index.AckRecords
import dev.npn.core.journal.ContentAddressedJournalWriter
import dev.npn.core.journal.HlcWatermarkAllocator
import dev.npn.core.journal.PendingOp
import dev.npn.core.util.NpnJson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test

/**
 * A bake in place while the keep gate shuts for a moment, scripted: a new device's marker arrives
 * before its first record, as in seed 77000011 at d77e8a99. The bake owes the keep store its original
 * unless the gate is shut as it decides ([KeepGateAtBake]), whatever the gate says before and after.
 * An app that leaves the original out then still fails the run, which is what [appBake] does.
 */
class KeepGateAtBakeSimulationTest {
    @Test
    fun aBakeWhoseGateShutsAsItDecidesOwesNoOriginal() =
        runTest {
            val simulation =
                baking { session ->
                    gate(session, open = false)
                    session.content.bakeInPlace(DOC) shouldBe BakeOutcome.Baked
                    fs
                        .allFiles()
                        .keys
                        .filter { NpnPaths.Keep.parse(it)?.first == DOC }
                        .shouldBeEmpty()
                    gate(session, open = true)
                }
            simulation.run()
            simulation.members[0]
                .sim.unkeptOriginals
                .shouldBeEmpty()
        }

    @Test
    fun anOriginalLeftOutWithTheGateOpenFailsTheRun() = runTest { failsUnkept { session -> appBake(session) } }

    /** The gate shut during this bake as well, but not as it decided. */
    @Test
    fun aGateThatShutOnlyBeforeTheRelinkExcusesNothing() =
        runTest {
            failsUnkept { session ->
                appBake(session, beforeRelink = {
                    gate(session, open = false)
                    fs.stat(PATH)
                    gate(session, open = true)
                })
            }
        }

    /** The gate shut and opened again during the relink's rescan, before the bake decided. */
    @Test
    fun aGateOpenAgainBeforeTheBakeDecidesExcusesNothing() =
        runTest {
            failsUnkept { session ->
                appBake(session, afterRelink = {
                    gate(session, open = false)
                    fs.stat(PATH)
                    gate(session, open = true)
                    fs.stat(PATH)
                })
            }
        }

    /** The gate, shut as the bake makes its last call before it decides, opens while that call runs. */
    @Test
    fun aGateThatOpensDuringTheLastCallBeforeTheDecisionExcusesNothing() =
        runTest {
            failsUnkept { session ->
                appBake(session, afterRelink = {
                    withContext(SimStrand()) { gate(session, open = false) }
                    fs.stat(PATH)
                    withContext(SimStrand()) { gate(session, open = true) }
                })
            }
        }

    /** The gate shuts once the bake decided, while its delete waits, and is open again as it ends. */
    @Test
    fun aGateThatShutsAfterTheBakeDecidedExcusesNothing() =
        runTest {
            failsUnkept { session ->
                appBake(session, afterRelink = {
                    fs.stat(PATH)
                    withContext(SimStrand()) { gate(session, open = false) }
                })
                gate(session, open = true)
            }
        }

    /** The gate shuts while the bake, which found it open, copies its original, and the copy never lands. */
    @Test
    fun aGateThatShutsWhileTheOriginalIsKeptExcusesNothing() =
        runTest {
            failsUnkept { session ->
                appBake(session, afterRelink = {
                    fs.stat(NpnPaths.Keep.path(DOC, world.clock.nowMillis()))
                    withContext(SimStrand()) { gate(session, open = false) }
                    fs.stat(PATH)
                })
                gate(session, open = true)
            }
        }

    /** The gate is shut before and after this bake, and open as it decides. */
    @Test
    fun aGateOpenOnlyAsTheBakeDecidesIsOpen() =
        runTest {
            failsUnkept(openBefore = false) { session ->
                appBake(session, beforeRelink = { gate(session, open = true) })
                gate(session, open = false, device = "another-new-device")
            }
        }

    private fun TestScope.failsUnkept(
        openBefore: Boolean = true,
        bake: suspend Baking.(LibrarySessionImpl) -> Unit,
    ) {
        val failure = shouldThrow<SimFailure> { baking(openBefore, bake).run() }
        failure.message shouldContain "a bake relinked ${DOC.take(10)}, the keep gate not shut"
    }

    /** The run whose first replica bakes [DOC] by [bake], as the generator's bake step does. */
    private fun TestScope.baking(
        openBefore: Boolean = true,
        bake: suspend Baking.(LibrarySessionImpl) -> Unit,
    ): SyncSimulation {
        val config = SimConfig.forSeed(SEED, STEPS).copy(quiesceEvery = STEPS * 2)
        val sync =
            SyncConfig.forSeed(config).let {
                it.copy(joinsAt = List(it.replicas) { 0 }, cloud = null, bisync = null, olderBuild = false)
            }
        return SyncSimulation(testScheduler, config, { step ->
            if (step == STEPS) {
                val member = members[0]
                members.forEach { it.fs.faults.disarmAll() }
                member.fs.externalWriteAtomic(PATH, BYTES)
                world.advance(SETTLED_MILLIS)
                repeat(SYNC_ROUNDS) {
                    members.forEach { each ->
                        world.read("${each.name} rescans") { each.replica.session!!.rescan() }
                    }
                    tool.flush()
                }
                world.read("${member.name} bakes") {
                    val session = member.replica.session!!
                    val baking = Baking(world, member.fs)
                    session.keepGate.refresh() shouldBe true
                    if (!openBefore) baking.gate(session, open = false)
                    val act =
                        Planned.Act("bake") {
                            baking.bake(it)
                            BAKED
                        }
                    bakeKeepingOriginal(member.sim, SimDoc(DOC, PATH), act).body(session)
                }
            }
        }, sync)
    }

    /** What a scripted bake does in the folder [fs] of its replica. */
    private class Baking(
        val world: SimWorld,
        val fs: InMemoryLibraryFileSystem,
    ) {
        /** Bring [device]'s marker, which shuts the gate, or then its record, which opens it, and read them. */
        suspend fun gate(
            session: LibrarySessionImpl,
            open: Boolean,
            device: String = "new-device",
        ) {
            if (open) {
                val record =
                    AckRecord(device = device, n = 1, atMillis = world.clock.nowMillis(), caps = AckRecords.CAPS)
                val bytes = NpnJson.Persisted.encodeToString(AckRecord.serializer(), record).encodeToByteArray()
                fs.externalWriteAtomic(AckRecords.path(device, 1), bytes)
            } else {
                fs.externalWriteAtomic("${NpnPaths.DEVICES_DIR}/$device/$device.json", "{}".encodeToByteArray())
            }
            session.keepGate.refresh() shouldBe open
        }

        /** A bake as the app would do it, but that deletes the original without a copy in the keep store. */
        suspend fun appBake(
            session: LibrarySessionImpl,
            beforeRelink: suspend () -> Unit = {},
            afterRelink: suspend () -> Unit = { fs.stat(PATH) },
        ) {
            val aside = NpnPaths.Temp.recoveryPath(beside = PATH, nonce = "unkept")
            fs.move(PATH, aside)
            fs.writeBytesOnce(PATH, REWRITTEN)
            beforeRelink()
            ContentAddressedJournalWriter(fs, "harness", HlcWatermarkAllocator(world.clock))
                .commit(listOf(PendingOp.relink(DOC, sha256Bytes(REWRITTEN))))
            afterRelink()
            fs.stat(aside)
            fs.delete(aside)
            session.rescan()
        }
    }

    private companion object {
        const val PATH = "baked while the gate shuts.pdf"
        val BYTES = SimPdf.bytes("gate at bake", "v", 990)
        val DOC = sha256Bytes(BYTES)
        val REWRITTEN = SimPdf.bytes("gate at bake, rewritten", "v", 991)
        const val SEED = 3L
        const val STEPS = 20
        const val SYNC_ROUNDS = 3
        const val SETTLED_MILLIS = 10L * 60L * 1000L
    }
}
