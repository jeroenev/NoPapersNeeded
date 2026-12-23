package dev.npn.core.index

import dev.npn.core.db.ProjectionStatus
import dev.npn.core.db.StatementLog
import dev.npn.core.fs.JvmLibraryFileSystem
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.custodyOver
import dev.npn.core.journal.LibrarySettingKeys
import dev.npn.core.journal.PendingOp
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.ReviewMode
import dev.npn.core.model.SystemProperty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A [LibraryFileSystem] that delegates everything to a real [JvmLibraryFileSystem] but records
 * every [readBytes] and [readTail] call so tests can assert the reconcile short-circuit avoids
 * re-reading already-applied, unchanged journal sources.
 */
private class CountingFileSystem(
    private val delegate: JvmLibraryFileSystem,
) : LibraryFileSystem by delegate {
    val reads = ArrayList<String>()

    fun journalReads(): List<String> = reads.filter { it.startsWith("${NpnPaths.JOURNAL_DIR}/") }

    override suspend fun readBytes(relPath: String): ByteArray {
        reads.add(relPath)
        return delegate.readBytes(relPath)
    }

    override suspend fun readTail(
        relPath: String,
        maxBytes: Int,
    ): ByteArray {
        reads.add(relPath)
        return delegate.readTail(relPath, maxBytes)
    }
}

/**
 * Exercises the two reconcile performance fixes at the accumulator + coordinator level:
 *  1. the stat-prefix short-circuit (no byte reads for already-applied unchanged sources), and
 *  2. bounded reprojection on reconcile (new events projected via refreshEvents, falling back to
 *     a full refold on mutation/removal/first-load).
 */
class ReconcilePerfTest {
    private val rig = IndexRig.create(files = ::CountingFileSystem)
    private val libRoot = rig.libRoot
    private val fs = rig.fs as CountingFileSystem
    private val db = rig.db
    private val clock = rig.clock
    private val indexer = rig.indexer
    private val accumulator = rig.accumulator

    @AfterTest
    fun teardown() = rig.close()

    /**
     * A coordinator over freshly-built engine pieces sharing the same library folder and index DB
     * — what the next app launch gets. Nothing carries over in memory, so this is the honest way
     * to test what opening an existing library costs and preserves.
     */
    private fun reopen(deviceId: String = "dev-main"): JournalCoordinator =
        JournalCoordinator(rig.writer(deviceId), Indexer(fs, db, clock, custody = custodyOver(fs)), freshAccumulator())

    private fun freshAccumulator(): MetadataAccumulator = MetadataAccumulator(fs, db)

    @Test
    fun secondReconcileDoesNotRereadUnchangedAppliedSources() =
        runTest {
            rig.writePdf("a.pdf", "alpha")
            rig.rescan()
            val docId = db.documentDao().requireRowAtPath("a.pdf").docId

            // A committed tag publishes a journal object; project it through the coordinator.
            val writer = rig.writer("dev-main")
            val coordinator = rig.coordinator(writer)
            coordinator.refreshState()
            clock.advance()
            coordinator.commitAndApply(listOf(PendingOp.tagAdd(docId, "invoice")))

            // First reconcile after the commit reads the newly-written object at most once.
            coordinator.reconcileMetadata()
            fs.reads.clear()

            // Second reconcile with nothing changed must not read any journal bytes at all.
            coordinator.reconcileMetadata()
            fs.journalReads() shouldContainExactly emptyList()

            // Tag still projected (no regression from the skip).
            db.tagDao().tagsForDocument(docId) shouldContainExactly listOf("invoice")
        }

    @Test
    fun incrementalReconcileMatchesFullRefreshProjection() =
        runTest {
            rig.writePdf("a.pdf", "alpha")
            rig.writePdf("b.pdf", "bravo")
            rig.rescan()
            val a = db.documentDao().requireRowAtPath("a.pdf").docId
            val b = db.documentDao().requireRowAtPath("b.pdf").docId

            val writer = rig.writer("dev-main")
            val coordinator = rig.coordinator(writer)
            coordinator.refreshState()

            // Commit some metadata locally (recorded directly, no reconcile read needed).
            clock.advance()
            coordinator.commitAndApply(
                listOf(
                    PendingOp.tagAdd(a, "receipt"),
                    PendingOp.fieldSet(a, FieldKeys.CORRESPONDENT, "acme"),
                ),
            )

            // A SECOND device publishes an object that reconcile will discover as a brand-new source.
            val remote = rig.writer("device-two")
            clock.advance()
            remote.commit(
                listOf(
                    PendingOp.tagAdd(b, "urgent"),
                    PendingOp.propSet(b, SystemProperty.REVIEWED, "true"),
                ),
            )

            // Reconcile via the bounded (incremental) path.
            coordinator.reconcileMetadata()

            val incrementalTagsA = db.tagDao().tagsForDocument(a)
            val incrementalTagsB = db.tagDao().tagsForDocument(b)
            val incrementalB = db.documentDao().requireByDocId(b)

            incrementalTagsA shouldContainExactly listOf("receipt")
            incrementalTagsB shouldContainExactly listOf("urgent")
            incrementalB.reviewed shouldBe true

            // Now force a full refold from the DB and assert the projection is identical.
            val fullState = accumulator.loadState()
            indexer.refreshState(fullState)

            db.tagDao().tagsForDocument(a) shouldContainExactly incrementalTagsA
            db.tagDao().tagsForDocument(b) shouldContainExactly incrementalTagsB
            val fullB = db.documentDao().requireByDocId(b)
            fullB.reviewed shouldBe incrementalB.reviewed
            db.documentDao().requireByDocId(a).correspondent shouldBe "acme"
        }

    /**
     * Seed a library with one document carrying a tag and a synced setting, leaving the projection
     * in the ready state a clean shutdown would. Returns the document id.
     */
    private suspend fun seedReadyLibrary(): String {
        rig.writePdf("a.pdf", "alpha")
        rig.rescan()
        val docId = db.documentDao().requireRowAtPath("a.pdf").docId
        val coordinator = rig.coordinator(rig.writer("dev-main"))
        coordinator.refreshState()
        clock.advance()
        coordinator.commitAndApply(
            listOf(
                PendingOp.tagAdd(docId, "invoice"),
                PendingOp.settingSet(LibrarySettingKeys.REVIEW_MODE, ReviewMode.UNTAGGED_ONLY.wire),
                PendingOp.settingSet("someLaterSetting", "on"),
            ),
        )
        return docId
    }

    @Test
    fun openWithUnchangedJournalReusesTheStoredProjection() =
        runTest {
            seedReadyLibrary()

            // Nothing touched the journal since the last session marked the projection ready, so the
            // open path must recognise the stored projection as current rather than refolding.
            freshAccumulator().reconcileOnOpen().shouldBeInstanceOf<OpenReconciliation.ProjectionCurrent>()
        }

    @Test
    fun openOnAFreshIndexRefolds() =
        runTest {
            rig.writePdf("a.pdf", "alpha")

            // No projection state at all: nothing to reuse, so it must fold.
            freshAccumulator().reconcileOnOpen().shouldBeInstanceOf<OpenReconciliation.Refolded>()
        }

    @Test
    fun openAfterAnotherDeviceWroteRefolds() =
        runTest {
            val docId = seedReadyLibrary()

            clock.advance()
            rig.writer("device-two").commit(listOf(PendingOp.tagAdd(docId, "urgent")))

            val outcome = freshAccumulator().reconcileOnOpen()
            outcome.shouldBeInstanceOf<OpenReconciliation.Refolded>()
            // And the refold really did pick the remote event up.
            outcome.state.effectiveTags(docId) shouldContain "urgent"
        }

    @Test
    fun reusedProjectionKeepsTagsPropsAndSyncedSettings() =
        runTest {
            val docId = seedReadyLibrary()
            val expectedHlc = db.metadataProjectionDao().state().shouldNotBeNull()

            val reopened = reopen()
            reopened.refreshState()

            // The document projection survived untouched...
            db.tagDao().tagsForDocument(docId) shouldContainExactly listOf("invoice")
            // ...the synced settings were seeded without folding the whole journal, every one of
            // them rather than a list of known keys...
            reopened.settingFlow(LibrarySettingKeys.REVIEW_MODE).first() shouldBe ReviewMode.UNTAGGED_ONLY.wire
            reopened.settingFlow("someLaterSetting").first() shouldBe "on"
            // ...and the ready marker (with its watermark) was left as the last session wrote it.
            val after = db.metadataProjectionDao().state().shouldNotBeNull()
            after.migrationState shouldBe ProjectionStatus.READY
            after.sourceMaxPhysical shouldBe expectedHlc.sourceMaxPhysical
            after.sourceSetFingerprint shouldBe expectedHlc.sourceSetFingerprint
        }

    /**
     * The whole point of leaving the fold unmaterialized is that writes still work. A tag-remove
     * is the sharpest case: building it needs the OR-set dots currently observed for (tag, doc),
     * which only exist in the folded state, so this fails outright if laziness is wrong.
     */
    @Test
    fun writeAfterAReusedOpenFoldsOnDemandAndSeesLiveDots() =
        runTest {
            val docId = seedReadyLibrary()

            val reopened = reopen()
            reopened.refreshState()
            clock.advance()

            reopened.commitBuilt { state -> state.tagRemovalOps(listOf(docId), "invoice") }

            db.tagDao().tagsForDocument(docId) shouldContainExactly emptyList()
        }

    /** A reused open must leave the next one reusable too, not silently poison the fingerprint. */
    @Test
    fun reusedOpenStaysReusableOnTheFollowingOpen() =
        runTest {
            seedReadyLibrary()

            reopen().refreshState()
            freshAccumulator().reconcileOnOpen().shouldBeInstanceOf<OpenReconciliation.ProjectionCurrent>()

            reopen().refreshState()
            freshAccumulator().reconcileOnOpen().shouldBeInstanceOf<OpenReconciliation.ProjectionCurrent>()
        }

    /**
     * The periodic metadata tick runs every 15 minutes for the life of the session. When nothing
     * changed it must not replay the journal — that would make an idle app pay boot cost forever.
     */
    @Test
    fun idleMetadataReconcileReadsNothingAndFoldsNothing() =
        runTest {
            seedReadyLibrary()

            val reopened = reopen()
            reopened.refreshState()
            fs.reads.clear()

            reopened.reconcileMetadata()

            fs.journalReads() shouldContainExactly emptyList()
            freshAccumulator().reconcile(currentState = null).state shouldBe null
        }

    /**
     * With the fold live, as after any write, an unchanged folder costs the tick its listing and one
     * row: no source row is read, however many edits the journal holds.
     */
    @Test
    fun aTickOverAnUnchangedListingReadsNoSourceRow() =
        runTest {
            val log = StatementLog()
            IndexRig.create(log).use { rig ->
                val docId = rig.indexed("a.pdf", "alpha")
                val coordinator = rig.coordinator()
                coordinator.refreshState()
                coordinator.commitAndApply(listOf(PendingOp.tagAdd(docId, "invoice")))
                // The commit's own object is new to the listing: this tick is a whole pass.
                coordinator.reconcileMetadata()
                log.clear()

                coordinator.reconcileMetadata()

                log.statements.filter { "metadata_sources" in it || "metadata_events" in it } shouldBe emptyList()
                // Room looks for what the pass before changed in a transaction of its own, as late as it likes.
                log.statements.filter { WRITE.containsMatchIn(it) && ROOMS_OWN !in it } shouldBe emptyList()
            }
        }

    /** What a tick finds after one it skipped is read as before: a new object, then one lost. */
    @Test
    fun aTickAfterASkippedOneStillFindsWhatChanged() =
        runTest {
            val docId = seedReadyLibrary()
            val coordinator = reopen()
            coordinator.refreshState()
            repeat(2) { coordinator.reconcileMetadata() }

            clock.advance()
            val published = rig.writer("device-two").commit(listOf(PendingOp.tagAdd(docId, "urgent")))
            coordinator.reconcileMetadata()
            db.tagDao().tagsForDocument(docId) shouldContainExactly listOf("invoice", "urgent")

            Files.delete(libRoot.resolve(published.relPath))
            repeat(2) { assertFailsWith<MetadataWriteBlocked> { coordinator.reconcileMetadata() } }
        }

    /**
     * An object the watcher took in between two ticks, gone again before the second (a sync tool
     * rolling back), leaves the listing the first one read, and the index an event no file holds.
     */
    @Test
    fun aTickBlocksOnAnObjectTakenInAndLostSinceTheLastOne() =
        runTest {
            val docId = seedReadyLibrary()
            val coordinator = reopen()
            coordinator.refreshState()
            // The bucket the object lands in is listed already, so only the object comes and goes.
            val published = rig.writer("device-two").commit(listOf(PendingOp.tagAdd(docId, "urgent")))
            val bytes = Files.readAllBytes(libRoot.resolve(published.relPath))
            Files.delete(libRoot.resolve(published.relPath))
            coordinator.reconcileMetadata()

            Files.write(libRoot.resolve(published.relPath), bytes)
            coordinator.ingestObject(published.relPath)
            Files.delete(libRoot.resolve(published.relPath))

            assertFailsWith<MetadataWriteBlocked> { coordinator.reconcileMetadata() }
        }

    /** An object store only a newer build knows has no file this build reads, and still blocks. */
    @Test
    fun aTickAfterASkippedOneSeesANewerObjectStore() =
        runTest {
            seedReadyLibrary()
            val coordinator = reopen()
            coordinator.refreshState()
            repeat(2) { coordinator.reconcileMetadata() }

            Files.createDirectories(libRoot.resolve("${NpnPaths.JOURNAL_DIR}/objects-v9-aa"))

            assertFailsWith<MetadataWriteBlocked> { coordinator.reconcileMetadata() }.block shouldBe
                WriteBlock.NEWER_FORMAT
        }

    /** A block lifts at the first tick that reads the journal whole again, the listing as it was before it. */
    @Test
    fun aTickLiftsABlockThoughTheListingIsTheOneReadBeforeIt() =
        runTest {
            seedReadyLibrary()
            val coordinator = reopen()
            coordinator.refreshState()
            coordinator.reconcileMetadata()
            val newer = libRoot.resolve("${NpnPaths.JOURNAL_DIR}/objects-v9-aa")
            Files.createDirectories(newer)
            assertFailsWith<MetadataWriteBlocked> { coordinator.reconcileMetadata() }

            Files.delete(newer)
            coordinator.reconcileMetadata()

            coordinator.writeBlock.value shouldBe null
        }

    /** A projection an earlier pass left behind is not ready, so an unchanged listing does not count. */
    @Test
    fun aTickOverAnUnchangedListingStillFinishesAnUnreadyProjection() =
        runTest {
            seedReadyLibrary()
            val coordinator = reopen()
            coordinator.refreshState()
            coordinator.commitAndApply(listOf(PendingOp.settingSet("later", "on")))
            coordinator.reconcileMetadata()
            val dao = db.metadataProjectionDao()
            dao.upsertState(dao.state().shouldNotBeNull().copy(migrationState = ProjectionStatus.RECONCILING))

            coordinator.reconcileMetadata()

            dao.state().shouldNotBeNull().migrationState shouldBe ProjectionStatus.READY
        }

    @Test
    fun removedSourceTriggersFullReprojectionAndValidation() =
        runTest {
            rig.writePdf("a.pdf", "alpha")
            rig.rescan()
            val docId = db.documentDao().requireRowAtPath("a.pdf").docId

            clock.advance()
            val published = rig.writer("other-device").commit(listOf(PendingOp.tagAdd(docId, "invoice")))
            val coordinator = rig.coordinator(rig.writer("dev-main"))
            coordinator.refreshState()
            coordinator.reconcileMetadata()

            // Deleting a previously-applied source with no validated replacement must latch the
            // write-block (SourceSetValidator.unheldEvents).
            Files.delete(libRoot.resolve(published.relPath))
            clock.advance()
            assertFailsWith<MetadataWriteBlocked> { coordinator.reconcileMetadata() }
            db
                .metadataProjectionDao()
                .state()
                .shouldNotBeNull()
                .migrationState shouldBe ProjectionStatus.FAILED
        }

    private companion object {
        val WRITE = Regex("^\\s*(INSERT|UPDATE|DELETE|REPLACE)\\b")
        const val ROOMS_OWN = "room_table_modification_log"
    }
}
