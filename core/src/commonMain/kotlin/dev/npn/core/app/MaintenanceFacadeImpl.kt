package dev.npn.core.app

import dev.npn.core.db.DeviceDatabase
import dev.npn.core.db.NpnDatabase
import dev.npn.core.db.SourceStatus
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.index.DuplicateResolver
import dev.npn.core.index.ImportResult
import dev.npn.core.index.JournalCoordinator
import dev.npn.core.index.ScanReport
import dev.npn.core.index.SplitFailure
import dev.npn.core.index.SplitService
import dev.npn.core.journal.JournalPath
import dev.npn.core.journal.JournalPaths
import dev.npn.core.journal.PendingOp
import dev.npn.core.model.FieldKeys
import dev.npn.core.util.NpnLog
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.warn
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * [MaintenanceFacade]: duplicates, relinks, splitting and the library check, each run as work the session owns. A
 * relink rescans, and hands that rescan's report to the session ([rescanned]), which follows it up
 * as its own.
 */
internal class MaintenanceFacadeImpl(
    private val lifetime: SessionLifetime,
    private val db: NpnDatabase,
    private val deviceDb: DeviceDatabase,
    private val fs: LibraryFileSystem,
    private val duplicates: DuplicateResolver,
    private val coordinator: JournalCoordinator,
    private val splitter: SplitService,
    private val verifier: LibraryVerifier,
    private val writer: MetadataWriterImpl,
    private val lifecycle: DocLifecycleImpl,
    private val rescanned: (ScanReport) -> Unit,
    private val log: NpnLog,
) : MaintenanceFacade {
    override suspend fun rebuildIndex(): RebuildOutcome =
        lifetime.owned {
            runCatchingCancellable { coordinator.rebuildIndex() }.fold(
                onSuccess = { RebuildOutcome.Rebuilt },
                onFailure = { failure ->
                    log.warn("Rebuilding the index from the library folder failed", failure)
                    RebuildOutcome.Failed
                },
            )
        }

    override suspend fun resolveDuplicate(
        docId: String,
        extraRelPath: String,
    ) = lifetime.owned { duplicates.resolveDuplicate(docId, extraRelPath) }

    override suspend fun applyRelink(
        oldDocId: String,
        newDocId: String,
    ) = lifetime.owned {
        // The relink's fold carries the old document's metadata onto the new id and marks the old
        // one superseded, which only a rescan projects; commitAndRescan runs both under the lock.
        // Its report is null when the relink stands but the rescan failed (logged); the last stays.
        val report = coordinator.commitAndRescan(listOf(PendingOp.relink(oldDocId, newDocId)))
        if (report != null) rescanned(report)
    }

    override suspend fun splitPdf(
        docId: String,
        segments: List<IntRange>,
    ): SplitOutcome = lifetime.owned { split(docId, segments) }

    override suspend fun verifyLibrary(onProgress: (LibraryVerificationProgress) -> Unit): LibraryVerificationReport =
        lifetime.owned { verifier.verify(verificationSource, onProgress) }

    /**
     * What a check reads: the documents the journal shows, placed by the index's rows (a document
     * whose row the index lost is still expected), and the objects the index applied.
     */
    private val verificationSource =
        object : VerificationSource {
            override suspend fun expectedDocuments(): List<ExpectedDocument> {
                val rows = db.documentDao().getAllRows().associateBy { it.docId }
                return coordinator.syncView(rows.keys, everyNamed = true).mapNotNull { (docId, folded) ->
                    ExpectedDocument.of(docId, rows[docId], folded)
                }
            }

            override suspend fun expectedDocument(docId: String): ExpectedDocument? =
                ExpectedDocument.of(
                    docId,
                    db.documentDao().getByDocId(docId),
                    coordinator.syncView(listOf(docId))[docId],
                )

            override suspend fun appliedSources(): List<String> =
                db
                    .metadataProjectionDao()
                    .allSources()
                    .filter { it.status == SourceStatus.APPLIED }
                    .map { it.path }

            override suspend fun unheldSources(
                gone: List<String>,
                listed: Set<String>,
            ): Set<String> =
                db
                    .metadataProjectionDao()
                    .eventHolders(gone)
                    .groupBy { Triple(it.sourcePath, it.eventDeviceId, it.eventSequence) }
                    .filterValues { holders -> holders.none { it.holderPath in listed } }
                    .keys
                    .mapTo(HashSet()) { it.first }
        }

    private val runningCheck = MutableStateFlow(LibraryVerificationRun())
    override val verification: StateFlow<LibraryVerificationRun> = runningCheck.asStateFlow()

    /** The check [startVerification] launched last; only the main thread starts or cancels one. */
    private var verificationJob: Job? = null

    override fun startVerification(): Boolean {
        val idle = runningCheck.value
        if (idle.running) return false
        val job =
            lifetime.scope.launch(start = CoroutineStart.LAZY) {
                runningCheck.value =
                    runCatchingCancellable {
                        verifyLibrary { progress -> runningCheck.update { it.copy(progress = progress) } }
                    }.fold(
                        onSuccess = { LibraryVerificationRun(report = it) },
                        onFailure = {
                            log.warn("Verifying the library failed", it)
                            LibraryVerificationRun(failure = it)
                        },
                    )
            }
        if (!runningCheck.compareAndSet(idle, LibraryVerificationRun(running = true))) {
            job.cancel()
            return false
        }
        // Cancelled, or never started on a closed session: no run, so no result either.
        job.invokeOnCompletion { runningCheck.update { run -> if (run.running) LibraryVerificationRun() else run } }
        verificationJob = job
        job.start()
        return !job.isCancelled
    }

    override fun cancelVerification() {
        verificationJob?.cancel()
        runningCheck.value = LibraryVerificationRun()
    }

    override fun clearVerification() {
        runningCheck.update { if (it.running) it else LibraryVerificationRun() }
    }

    private suspend fun split(
        docId: String,
        segments: List<IntRange>,
    ): SplitOutcome {
        val parts =
            when (val result = splitter.split(docId, segments)) {
                is SplitService.Result.Failed -> return SplitOutcome.Failed(result.reason)
                is SplitService.Result.Done -> result.parts
            }
        val partIds =
            parts.map {
                when (it) {
                    is ImportResult.Imported -> it.docId
                    is ImportResult.Duplicate -> it.existingDocId
                }
            }
        // Only the parts the split made get the original's metadata. A part whose bytes were a
        // document already (a duplicate, or one the import brought back) keeps its own.
        val made = parts.filterIsInstance<ImportResult.Imported>().filterNot { it.broughtBack }.map { it.docId }
        var finished = false
        try {
            // Trash last, so a failure anywhere leaves the original untouched; the parts the split
            // made are then taken back, from wherever the storage-path rules moved them, each deleted
            // for good in the journal before its file goes (another device may have it by then).
            // Metadata already copied onto them, and the paths the rules chose, stay in the journal
            // under their hashes, unused: a retry makes other bytes (the PDF writer stamps each
            // file's /ID with the time).
            val _ =
                runCatchingCancellable {
                    copyMetadataToParts(docId, made)
                    // Null for an original trashed or deleted meanwhile: it is out of the library, as
                    // the split wants it, so the split is done.
                    lifecycle.trashDoc(docId)
                }.getOrElse {
                    log.warn("Finishing the split of $docId failed; taking its parts back", it)
                    return SplitOutcome.Failed(SplitFailure.NOT_COMPLETED)
                }
            finished = true
        } finally {
            @Suppress("SuspendFunInFinallySection") // rollBack runs in NonCancellable itself.
            if (!finished) splitter.rollBack(parts)
        }
        return SplitOutcome.Done(partIds)
    }

    /**
     * Carry tags and single-value properties of the split source onto the parts it made, [partIds],
     * as the source holds them: a value that no longer fits its field's type is carried as it is
     * ([MetadataWriterImpl.copyAsStored]), not a reason to fail the split.
     *
     * One edit ([MetadataWriter.applyEdits]) for every part rather than a setter per tag and per property:
     * the setters each re-run the storage path rules, so a source with several tags would rename
     * every part once per tag before it settled. Parts are brand-new files, so those intermediate
     * names are churn no replica needs to see.
     *
     * All-or-nothing across the parts is what this path wants: the parts were created together
     * from one source, so a half-copied set is worse than none, and the caller's retry is a rerun
     * of the same split.
     */
    private suspend fun copyMetadataToParts(
        docId: String,
        partIds: List<String>,
    ) {
        db.documentDao().getByDocId(docId) ?: return
        val tags = db.tagDao().tagsForDocument(docId)
        // Every field carries onto the parts except the ones that describe the whole document
        // (title, notes): a part is not "the" invoice, and its notes would be misleading.
        val fields = db.documentFieldDao().valuesOf(docId).filterKeys { it !in FieldKeys.NOT_INHERITED_ON_SPLIT }
        writer.copyAsStored(partIds, addTags = tags, fields = fields)
    }

    override suspend fun diagnostics(): LibraryDiagnostics =
        lifetime.owned {
            val journalObjects =
                fs
                    .listAllUnder(NpnPaths.JOURNAL_DIR)
                    .count { JournalPaths.classify(it.relPath) is JournalPath.ObjectV2 }
            indexCounts().copy(journalObjects = journalObjects)
        }

    override suspend fun counts(): LibraryDiagnostics = lifetime.owned { indexCounts() }

    /** The counts the index and the device's queues hold; [LibraryDiagnostics.journalObjects] is left 0. */
    private suspend fun indexCounts() =
        LibraryDiagnostics(
            liveDocuments = db.documentDao().countLive(),
            trashedDocuments = db.documentDao().countTrashed(),
            missingDocuments = db.documentDao().countMissing(),
            tags = db.tagDao().names().size,
            fields = db.fieldDefDao().all().size,
            ocrQueue = deviceDb.ocrQueueDao().countActive().first(),
            enrichmentQueue = deviceDb.aiEnrichQueueDao().count(),
            editRuns = deviceDb.aiEditJobDao().countJobs(),
        )
}
