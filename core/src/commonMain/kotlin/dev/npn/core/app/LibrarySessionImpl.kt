package dev.npn.core.app

import dev.npn.core.ai.AiChat
import dev.npn.core.ai.AiFacadeImpl
import dev.npn.core.ai.AiPriceBook
import dev.npn.core.ai.AiPrices
import dev.npn.core.ai.AiSuggest
import dev.npn.core.ai.RoomAiLedger
import dev.npn.core.ai.UnattendedAiPolicy
import dev.npn.core.app.aiedit.AiAutoEnricher
import dev.npn.core.app.aiedit.AiEditQueue
import dev.npn.core.db.isLive
import dev.npn.core.einvoice.EInvoiceDetector
import dev.npn.core.fs.DocumentFacts
import dev.npn.core.fs.ExternalSource
import dev.npn.core.fs.KeepStore
import dev.npn.core.fs.TrashOps
import dev.npn.core.fs.holds
import dev.npn.core.fs.readDocument
import dev.npn.core.index.AckRecords
import dev.npn.core.index.AuthoredObjects
import dev.npn.core.index.DeviceIdentity
import dev.npn.core.index.DuplicateResolver
import dev.npn.core.index.EmptyImportException
import dev.npn.core.index.ImportResult
import dev.npn.core.index.ImportService
import dev.npn.core.index.IndexProgress
import dev.npn.core.index.Indexer
import dev.npn.core.index.JournalCoordinator
import dev.npn.core.index.PendingIntents
import dev.npn.core.index.RemovedImportException
import dev.npn.core.index.ScanReport
import dev.npn.core.index.SplitService
import dev.npn.core.index.SupersededImportException
import dev.npn.core.index.WriteBlock
import dev.npn.core.index.WriteSettle
import dev.npn.core.index.holdsDocument
import dev.npn.core.journal.PendingOp
import dev.npn.core.mail.DeviceMailCursors
import dev.npn.core.mail.MailDocumentSink
import dev.npn.core.mail.MailImportResult
import dev.npn.core.mail.MailService
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.SystemProperty
import dev.npn.core.ocr.OcrEngineSelector
import dev.npn.core.ocr.OcrPipeline
import dev.npn.core.pathrules.StoragePathRuleApplicator
import dev.npn.core.pdf.CreationDates
import dev.npn.core.pdf.RenderGate
import dev.npn.core.pdf.ThumbnailService
import dev.npn.core.rules.RuleApplier
import dev.npn.core.sync.JournalDocView
import dev.npn.core.sync.SyncEngine
import dev.npn.core.sync.SyncHooks
import dev.npn.core.sync.SyncJournal
import dev.npn.core.sync.SyncService
import dev.npn.core.util.NpnLog
import dev.npn.core.util.Sensitive.Kind.DOCUMENT
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.runLogged
import dev.npn.core.util.sensitive
import dev.npn.core.util.warn
import dev.npn.core.work.EndpointHealth
import dev.npn.core.work.QueueDrainer
import dev.npn.core.work.drainedQueue
import dev.npn.core.xmp.BakeService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Everything wired for one opened library folder: every part of the session, each built once, in
 * dependency order, over the journal [coordinator] of this installation's [deviceId]. The one place
 * to look for where a facet comes from and what it is given. Construction only wires; what opening
 * has to do to the library's data before the session starts is [prepare]'s.
 *
 * [openSession] builds it once it has settled the device identity and folded the journal
 * ([foldJournal]), then runs [prepare]; the host then [start]s it.
 *
 * The session itself is the library's lifecycle and its ingest: imports, rescans, the folder watch
 * and the periodic reconcile. Every other facet is its own object, built here.
 *
 * Everything the session runs — background loops, queue drains, caller-driven operations — belongs
 * to one [SessionLifetime] under [SessionDeps.scope], so [close] stops all of it at once, for good.
 */
@Suppress("LargeClass") // The one wiring of every part: split, each facet would be declared twice again.
internal class LibrarySessionImpl(
    private val deps: SessionDeps,
    private val lifetime: SessionLifetime,
    /** Internal, not private, for the library simulation, which writes as a released build would. */
    internal val coordinator: JournalCoordinator,
    indexer: Indexer,
    /** This installation's device id in the library's journal ([DeviceIdentity]). */
    internal val deviceId: String,
) : LibrarySession,
    IngestFacade {
    private val db = deps.db
    private val fs get() = deps.fs
    override val log: NpnLog get() = deps.log
    override val writeBlock: StateFlow<WriteBlock?> get() = coordinator.writeBlock

    /** The journal actors this installation published, which history labels "This device". */
    private val localActors = LocalJournalActors(deps.deviceDb.keyValueDao())

    /** Every paid AI request this device makes for this library is recorded here; never synced. */
    private val aiLedger = RoomAiLedger(deps.deviceDb.aiUsageDao())

    /**
     * What a model costs: catalog prices this device keeps fresh where the host fetches them
     * ([SessionDeps.priceSource]), else the build's snapshot.
     */
    private val aiPrices: AiPrices =
        deps.priceSource?.let { source ->
            AiPriceBook(
                store = deps.deviceDb.keyValueDao(),
                source = source,
                clock = deps.clock,
                scope = lifetime.scope,
                log = log,
                ownWrite = { lifetime.owned(it) },
            )
        } ?: AiPrices.Snapshot

    override val aiSpend: AiSpendFacade =
        AiSpendFacadeImpl(
            fts = db.ftsDao(),
            dao = deps.deviceDb.aiUsageDao(),
            ledger = aiLedger,
            prices = aiPrices,
            configProvider = deps.settings.aiConfig,
            clock = deps.clock,
        )

    /**
     * Opened by the session's first rescan that succeeds ([afterRescan]). Each drain treats a
     * document without a row as gone and drops this device's work for it, but until then an index
     * may not know the library's documents (a rebuilt one has no rows at all), so no drain starts
     * before it.
     */
    private val rescanned = CompletableDeferred<Unit>()

    /** Completed once the initial rescan [start] launched has ended, however it ended. */
    private val initialRescanEnded = CompletableDeferred<Unit>()

    override val reviewConfig: ReviewConfigFacade = JournalReviewConfig(coordinator, db.documentDao(), lifetime)

    /**
     * Chat, suggestions and the AI OCR engine: one facade, so the vision calls share the cached
     * endpoint client with chat and edits. It backs both AI facets, which only narrow the type a
     * consumer sees.
     */
    private val ai =
        AiFacadeImpl(
            db,
            chats = deps.deviceDb.keyValueDao(),
            ownWrite = { lifetime.owned(it) },
            clock = deps.clock,
            reviewModeProvider = { reviewConfig.reviewMode.first() },
            ledger = aiLedger,
            prices = aiPrices,
            log = log,
            configProvider = deps.settings.aiConfig,
        ).also { lifetime.releaseOnClose(it::close) }
    override val aiChat: AiChat = ai
    override val aiSuggest: AiSuggest = ai

    /** What this device may spend on the endpoint unattended, for enrichment and OCR alike. */
    private val policy =
        UnattendedAiPolicy(
            spentLast30Days = { aiLedger.totals(deps.clock.nowMillis() - AI_SPEND_WINDOW_MS) },
            held = deps.settings.holdUnattendedAi,
            readConfig = deps.settings.aiConfig,
        )

    /**
     * The one cooldown of [ai]'s endpoint, shared by every queue that calls it (automatic enrichment
     * and queued edit runs), so they do not each probe an endpoint that is down.
     */
    private val endpointHealth = EndpointHealth()

    override val documents: DocumentRepository =
        DocumentRepositoryImpl(db, mapping = deps.computation, origins = localActors::origins)
    override val tags: TagRepository = TagRepositoryImpl(db.tagDao())
    override val savedViews = SavedViewRepositoryImpl(coordinator, lifetime)
    override val fieldRegistry = FieldRegistryImpl(db, coordinator, lifetime)
    override val storagePath = JournalStoragePath(coordinator, lifetime)

    private val pathRules =
        StoragePathRuleApplicator(deps.fs, db, storagePath::rule) { docId, path ->
            coordinator.commitBuilt { state ->
                // Once per change: a document that cannot follow its location (storage that cannot
                // move it, a move that keeps failing) would have it journaled again after every write.
                if (state.inheritedProp(docId, SystemProperty.STORAGE_PATH) == path) {
                    emptyList()
                } else {
                    listOf(PendingOp.propSet(docId, SystemProperty.STORAGE_PATH, path))
                }
            }
        }

    /** The rules' cache in the index, mirrored from the journal when another device's list arrives. */
    internal val ruleSource = AutoMatchRuleSource(db.autoMatchRuleDao(), coordinator, log)

    /** Runs the auto-match rules on a document: after a field write, and on text new to the library. */
    private val ruleApplier =
        RuleApplier(
            rules = ruleSource::current,
            ftsDao = db.ftsDao(),
            documentDao = db.documentDao(),
            coordinator = coordinator,
            onMetadataApplied = pathRules::applyFor,
        )
    override val rules: AutoMatchRuleRepository =
        AutoMatchRuleRepositoryImpl(db.autoMatchRuleDao(), ruleSource, ruleApplier, coordinator, lifetime, deps.ids)

    private val bakes = BakeLock()
    private val trash = TrashOps(deps.fs)
    override val trashRetention = JournalTrashRetention(coordinator, lifetime)

    /** The library's reminder dates and the daily check built on them; the device's claims in `device.db`. */
    override val reminders: RemindersFacade =
        JournalReminders(
            coordinator = coordinator,
            indexDb = db,
            notifications = deps.deviceDb.reminderNotificationDao(),
            deviceKv = deps.deviceDb.keyValueDao(),
            lifetime = lifetime,
            clock = deps.clock,
            log = log,
        )

    /**
     * This library's devices' acknowledgment records: this installation writes its own after each
     * background rescan, and the purge waits for every active device's.
     */
    private val ackRecords =
        AckRecords(
            fs = deps.fs,
            db = db,
            authored = AuthoredObjects(deps.deviceDb.keyValueDao()),
            clock = deps.clock,
            deviceId = deviceId,
            installationId = deps.installationId,
            ids = deps.ids,
        )

    /** The keep store: copies of the documents the app took from their path or put back. */
    private val keepStore = KeepStore(deps.fs, deps.installationId, deps.ids)

    /** Whether every device reads the keep store, so this one may write it; read after each background rescan. */
    internal val keepGate =
        KeepGate(ackRecords, coordinator::setting, deps.clock).also { gate ->
            // A build that lists keep-v1 reads doc-undelete too: once every device does, it is written.
            coordinator.undeleteRead = { gate.open }
        }

    /** This device's durable intents: what a crash cut short, settled before each background rescan. */
    internal val intents =
        PendingIntents(
            deps.deviceDb.pendingOpDao(),
            deps.fs,
            keepStore,
            keepOn = { keepGate.open },
            clock = deps.clock,
            log = log,
            ids = deps.ids,
        )

    /** The devices that share the library, and their retirement. */
    override val devices: DevicesFacade =
        JournalDevices(coordinator, ackRecords, lifetime, deps.clock, deviceId, keepGate)

    /** The trash auto-purge by [trashRetention], run after each [backgroundRescan]. */
    internal val trashPurge =
        TrashPurge(
            coordinator,
            db,
            trash,
            trashRetention,
            deps.clock,
            log,
            CausalPurge(ackRecords, coordinator::setting, deps.clock),
            keepStore,
        )

    /** Backs both write facets, [meta] and [tagAdmin], which only narrow the type a consumer sees. */
    private val writer =
        MetadataWriterImpl(
            lifetime,
            coordinator,
            db,
            pathRules,
            log,
            applyAutoMatch = { ruleApplier.applyToDoc(it, organize = false) },
        )
    override val meta: MetadataWriter = writer
    override val tagAdmin: TagAdmin = writer

    override val docLifecycle =
        DocLifecycleImpl(
            lifetime,
            coordinator,
            db,
            deps.fs,
            trash,
            log,
            bakes,
            clock = deps.clock,
            followUp = writer::followUpRelocation,
            keep = keepStore,
            keepOn = { keepGate.open },
            operations = intents,
            ids = deps.ids,
        )

    /** Automatic AI enrichment: unattended, so it writes through [writer] without review. */
    private val enrichment =
        drainedQueue(lifetime.scope, "AI enrichment queue", log, ready = rescanned, build = { onEnqueued ->
            AiAutoEnricher(
                documentDao = db.documentDao(),
                ftsDao = db.ftsDao(),
                queueDao = deps.deviceDb.aiEnrichQueueDao(),
                ai = ai,
                meta = writer,
                fieldRegistry = fieldRegistry,
                policy = policy,
                clock = deps.clock,
                health = endpointHealth,
                canWrite = coordinator::canWrite,
                onEnqueued = onEnqueued,
            )
        }, step = AiAutoEnricher::processNext)

    /**
     * A rescan the OCR pipeline asks for once a file it read no longer hashes to its document
     * (replaced, or still being written). Conflated, since one rescan sorts out every such file;
     * consumed once the session [start]s.
     */
    private val staleFiles = Channel<Unit>(Channel.CONFLATED)

    /**
     * The report of a rescan a relink or a bake ran under the journal's lock, which the session then
     * follows up as it does its own ([afterRescan]). Conflated, since the latest rescan saw the
     * library last; consumed once the session [start]s.
     */
    private val otherRescans = Channel<ScanReport>(Channel.CONFLATED)

    private val ocrEngines = OcrEngineSelector(local = deps.ocrEngine, ai = ai.ocrEngine, aiAuto = policy::autoOcr)

    /**
     * This device's OCR pipeline. Text this device just produced runs the library's auto-match rules,
     * then queues the enrichment, so rule-applied tags and fields are part of what a paid follow-up
     * sees. Text only re-indexed (a rebuild, a synced sidecar) runs neither.
     */
    private val ocrPipeline =
        OcrPipeline(
            fs = deps.fs,
            pdfEngine = deps.pdfEngine,
            engines = ocrEngines,
            index = db,
            ocrQueueDao = deps.deviceDb.ocrQueueDao(),
            deviceId = deviceId,
            language = deps.settings.ocrLanguage,
            clock = deps.clock,
            onTextProduced = { docId, text -> ruleApplier.applyToDoc(docId, text) },
            // Only the *intent* is recorded here: this runs on the OCR queue-drain thread, where a
            // network call would stall OCR of every remaining document.
            onOcrProduced = { docId -> enrichment.queue.enqueue(docId) },
            onStaleFile = { staleFiles.trySend(Unit) },
        )

    /** Ends a bake in place, handing the document's text on through [ocrPipeline]. */
    private val bakeRelink =
        BakeRelink(
            coordinator,
            ocrPipeline,
            deps.deviceDb.aiEnrichQueueDao(),
            log,
            rescanned = { otherRescans.trySend(it) },
        )

    // Single shared gate so thumbnail + page rendering share one bounded concurrency budget and a
    // first-load burst (e.g. 200 PDFs) cannot flood the dispatchers.
    private val renderGate = RenderGate(deps.renderParallelism, deps.computation)

    private val creationDates =
        CreationDates(
            deps.pdfEngine,
            deps.fs,
            db.documentDao(),
            renderGate,
            log,
            onStaleFile = { staleFiles.trySend(Unit) },
        )

    /**
     * What the journal says of a document, each answer read under the writer lock: for a delete a
     * step outside it makes by a fact that never goes back, such as a bake's original once its relink
     * stands ([dev.npn.core.fs.DeleteGate]).
     */
    private val journalFacts =
        object : DocumentFacts {
            override suspend fun isDeleted(docId: String): Boolean = coordinator.serialized { it.isDeleted(docId) }

            override suspend fun isTrashed(docId: String): Boolean = coordinator.serialized { it.isTrashed(docId) }

            override suspend fun successorOf(docId: String): String = coordinator.serialized { it.successorOf(docId) }
        }

    override val content: DocContentFacade =
        DocContentFacadeImpl(
            lifetime,
            db,
            deps.fs,
            deps.pdfEngine,
            ThumbnailService(
                engine = deps.pdfEngine,
                fs = deps.fs,
                store = deps.thumbnailStore,
                documentDao = db.documentDao(),
                renderGate = renderGate,
            ),
            BakeService(
                deps.fs,
                deps.xmpIO,
                log,
                deps.ids,
                indexer.bakeAsides,
                ::shownWithoutItsFile,
                journalFacts,
                keep = keepStore,
                keepOn = { keepGate.open },
                operations = intents,
                clock = deps.clock,
            ),
            coordinator,
            relinkBake = bakeRelink::relink,
            renderGate,
            bakes,
            log,
        )

    private val importService =
        ImportService(
            fs = deps.fs,
            db = db,
            ocrQueueDao = deps.deviceDb.ocrQueueDao(),
            clock = deps.clock,
            ruleProvider = storagePath::rule,
            serialize = { coordinator.serialized(block = it) },
            log = log,
            ids = deps.ids,
            keep = keepStore,
            keepOn = { keepGate.open },
        )

    /** Bulk AI edits handed to the background; their writes wait for a human review. */
    private val edits =
        drainedQueue(lifetime.scope, "AI edit queue", log, ready = rescanned, build = { onEnqueued ->
            AiEditQueue(
                dao = deps.deviceDb.aiEditJobDao(),
                documents = documents,
                content = content,
                meta = writer,
                ai = ai,
                fieldRegistry = fieldRegistry,
                tags = tags,
                readConfig = deps.settings.aiConfig,
                clock = deps.clock,
                health = endpointHealth,
                onEnqueued = onEnqueued,
                ownWrite = { lifetime.owned(it) },
                newJobId = deps.ids::next,
                held = deps.settings.holdUnattendedAi,
            )
        }, step = AiEditQueue::processNext)
    override val aiEditQueue: AiEditQueue = edits.queue

    /** Drains the OCR queue, for [ocr] and [work] alike. */
    private val ocrWorker =
        QueueDrainer(lifetime.scope, "OCR queue", log, ready = rescanned, step = ocrPipeline::processNext)

    override val ocr =
        OcrFacadeImpl(
            lifetime = lifetime,
            documentDao = db.documentDao(),
            queue = deps.deviceDb.ocrQueueDao(),
            pipeline = ocrPipeline,
            engines = ocrEngines,
            writer = writer,
            content = content,
            worker = ocrWorker,
            spend = aiSpend,
            clock = deps.clock,
        )

    override val maintenance: MaintenanceFacade =
        MaintenanceFacadeImpl(
            lifetime = lifetime,
            db = db,
            deviceDb = deps.deviceDb,
            fs = deps.fs,
            duplicates =
                DuplicateResolver(
                    fs = deps.fs,
                    documentDao = db.documentDao(),
                    duplicateDao = db.duplicateDao(),
                    ids = deps.ids,
                    serialize = { step -> coordinator.serialized { step() } },
                ),
            coordinator = coordinator,
            splitter = SplitService(deps.fs, deps.pdfEngine, importService, db.documentDao(), log),
            verifier = LibraryVerifier(deps.fs, deps.clock, log),
            writer = writer,
            lifecycle = docLifecycle,
            rescanned = { otherRescans.trySend(it) },
            log = log,
        )

    /** The three drained queues, which wait for [rescanned]. */
    override val work =
        SessionWork(
            lifetime = lifetime,
            ocr = ocrWorker,
            enrichment = enrichment.worker,
            edits = edits.worker,
            reader =
                WorkQueueReader(
                    db.documentDao(),
                    deps.deviceDb.ocrQueueDao(),
                    deps.deviceDb.aiEnrichQueueDao(),
                    deps.deviceDb.aiEditJobDao(),
                    ocrPipeline.inFlight,
                    edits.queue.inFlight,
                    db.invalidationTracker.createFlow("documents"),
                ),
        )

    /**
     * Cloud sync through the host's transfer engine, null when the host wired none. A pass folds the
     * journal objects it brought in, and the rescan it runs for the PDFs it moved is followed up as a
     * relink's is ([otherRescans]). The engine a transport keeps running is stopped with the session.
     */
    private val syncService: SyncService? =
        deps.syncTransport?.let { transport ->
            lifetime.releaseOnClose(transport::close)
            deps.syncStaging?.let { staging ->
                SyncService(
                    transport = transport,
                    engine =
                        SyncEngine(
                            deps.fs,
                            db,
                            deps.deviceDb,
                            staging,
                            deps.installationId,
                            SessionSyncHooks(),
                            deps.clock,
                            deps.ids,
                            log,
                        ),
                    kv = deps.deviceDb.keyValueDao(),
                    clock = deps.clock,
                    setup = deps.syncSetup,
                    owned = { pass -> lifetime.owned(pass) },
                    log = log,
                )
            }
        }
    override val sync: SyncFacade = syncService ?: NoSyncFacade

    // The session is the ingest facet itself.
    override val ingest: IngestFacade get() = this

    /**
     * Whether the library shows the document [docId] while no file at its row's path holds its bytes
     * (its row is missing, or names a path another file took): a bake's leftover temporary file
     * holding them may be its only copy ([BakeService]). A hash with no row counts only when an event
     * names it (the journal calls any id it never saw current): another device's bake whose relink
     * arrived first, not a failed bake's output that no relink names.
     */
    private suspend fun shownWithoutItsFile(docId: String): Boolean {
        val row = db.documentDao().getByDocId(docId)
        if (row != null && (row.trashed || row.deleted)) return false
        // No row yet: another device's bake, whose relink arrived before a rescan gave its output a
        // row, is still a document the journal names, and these bytes may be its only copy here.
        val shown = coordinator.serialized { it.isCurrent(docId) && (row != null || it.isNamed(docId)) }
        return shown && (row == null || !deps.fs.holds(row.relPath, docId))
    }

    /** What a sync pass asks of the session: the journal's answers, a fold, a rescan. */
    private inner class SessionSyncHooks : SyncHooks {
        override suspend fun journalReady(): Boolean = coordinator.canWrite()

        override suspend fun journalView(docIds: Collection<String>): Map<String, JournalDocView> =
            coordinator.syncView(docIds)

        override suspend fun metadataArrived() {
            coordinator.reconcileMetadata()
            ocrPipeline.reconcileSidecars()
        }

        override suspend fun documentsChanged() {
            otherRescans.trySend(coordinator.rescan())
        }

        override suspend fun trashRetentionDays(): Int? = trashRetention.current()

        override suspend fun trashTimes(): Map<String, Long?> = trashPurge.trashTimes()

        override suspend fun <T> serialized(block: suspend (SyncJournal) -> T): T =
            coordinator.serialized { journal ->
                block(
                    object : SyncJournal {
                        override suspend fun isDeleted(docId: String): Boolean = journal.isDeleted(docId)

                        override suspend fun isTrashed(docId: String): Boolean = journal.isTrashed(docId)

                        override suspend fun isCurrent(docId: String): Boolean = journal.isCurrent(docId)

                        override suspend fun successorOf(docId: String): String = journal.successorOf(docId)
                    },
                )
            }
    }

    /**
     * Email's way into the library: the import path every picked file takes, except that bytes of a
     * document the user trashed or deleted stay out. Mail is read again on its own (a start point
     * moved back, a renumbered folder, another device setting the account up), and that must not
     * undo what the user removed.
     */
    internal val mailSink: MailDocumentSink =
        object : MailDocumentSink {
            override suspend fun importPdf(
                bytes: ByteArray,
                suggestedName: String,
            ): MailImportResult = owned { importFromMail(suggestedName, bytes).first }

            override suspend fun emailPdfOf(messageId: String): MailImportResult? =
                owned {
                    val known = db.documentFieldDao().documentsWith(FieldKeys.EMAIL_MESSAGE_ID, messageId)
                    when {
                        known.any { it.isLive && fs.holdsDocument(it) } -> MailImportResult.Duplicate

                        known.any { it.trashed || it.deleted } -> MailImportResult.Removed

                        // None, or only one whose file is gone: made again, as any import brings it back.
                        else -> null
                    }
                }

            override suspend fun importEmailPdf(
                bytes: ByteArray,
                suggestedName: String,
                messageId: String?,
            ): MailImportResult =
                owned {
                    val (result, docId) = importFromMail(suggestedName, bytes)
                    if (docId != null && messageId != null) {
                        log.runLogged("Recording the Message-ID of an email PDF") {
                            writer.fillExtracted(docId, mapOf(FieldKeys.EMAIL_MESSAGE_ID to messageId))
                        }
                    }
                    result
                }

            override suspend fun importImage(
                bytes: ByteArray,
                suggestedName: String,
            ): MailImportResult =
                owned {
                    val pdf =
                        runCatchingCancellable { deps.pdfEngine.imagesToPdf(listOf(bytes)) }.getOrElse {
                            log.warn("Making a PDF of an email image failed", it)
                            return@owned MailImportResult.Failed
                        }
                    importFromMail(suggestedName, pdf).first
                }
        }

    /**
     * What importing [bytes] from an email came to, and the document they are when they are one the
     * library shows. [name] comes from the email (a subject, an attachment's name): no log line may
     * carry it.
     */
    private suspend fun importFromMail(
        name: String,
        bytes: ByteArray,
    ): Pair<MailImportResult, String?> {
        val result = runCatchingCancellable { importService.importBytes(bytes, name, reviveRemoved = false) }
        if (result.exceptionOrNull() is RemovedImportException) return MailImportResult.Removed to null
        val outcome = fillEInvoiceFields(importing { result.getOrThrow() }, holdForReview = true)
        val docId =
            when (outcome) {
                is ImportOutcome.Imported -> outcome.docId
                is ImportOutcome.Duplicate -> outcome.existingDocId
                is ImportOutcome.Failed -> null
            }
        return outcome.toMailResult() to docId
    }

    /**
     * Made by [prepare], after what opening does to the library's data, before the session is handed
     * out: its state starts following the journal's settings on the session's scope as it is made.
     */
    private lateinit var mailService: MailService

    override val mail: MailFacade =
        object : MailFacade {
            override val state get() = mailService.state

            override suspend fun saveAccount(
                account: dev.npn.core.mail.MailAccount,
                password: String?,
                device: dev.npn.core.mail.MailDeviceChoices,
            ) = lifetime.owned { mailService.saveAccount(account, password, device) }

            override suspend fun clearPassword() = lifetime.owned { mailService.clearPassword() }

            override suspend fun lookUpPassword() = lifetime.owned { mailService.lookUpPassword() }

            override suspend fun testConnection(
                account: dev.npn.core.mail.MailAccount,
                password: String?,
                allowPlain: Boolean,
            ) = lifetime.owned { mailService.testConnection(account, password, allowPlain) }

            override suspend fun checkNow() = lifetime.owned { mailService.checkNow() }

            override suspend fun retryPassedOver() = lifetime.owned { mailService.retryPassedOver() }

            override fun cancelCheck() = mailService.cancelCheck()

            override val importedDocuments get() = mailService.importedDocuments
        }

    /**
     * What opening does to the library's data once everything is wired, before the session starts:
     * saved views an older index kept move into the journal (best effort), and the rules' cache
     * catches up with the journal's list. Then the mail service is made ([mailService]).
     */
    suspend fun prepare() {
        deps.upgradeAtOpen("Moving saved views into the journal") { savedViews.adoptIndexViews(db) }
        ruleSource.mirror()
        mailService =
            MailService(
                store = JournalMailAccount(coordinator, lifetime),
                credentials = deps.mailCredentials,
                // This installation's id in this library: one per library on the desktop, so two
                // libraries' keyring entries stay apart.
                keyScope = deviceId,
                cursors = DeviceMailCursors(deps.deviceDb.mailCursorDao(), deps.deviceDb.keyValueDao()),
                transport = deps.mailTransport,
                sink = mailSink,
                pdfRenderer = deps.mailPdfRenderer,
                clock = deps.clock,
                log = deps.log,
                scope = lifetime.scope,
            )
    }

    private val scanReports = MutableStateFlow<ScanReport?>(null)
    override val lastScanReport: Flow<ScanReport?> = scanReports.asStateFlow()

    override val scanProgress: Flow<IndexProgress?> = indexer.scanState

    private var started = false

    // Every facet write runs here rather than on the caller's coroutine; see SessionLifetime.owned.
    private suspend fun <T> owned(block: suspend () -> T): T = lifetime.owned(block)

    override suspend fun rescan(): ScanReport =
        owned {
            // What a crash cut short of this device's operations is settled first, by the journal
            // as it stands, so the rescan reads the folder as those operations meant to leave it.
            log.runLogged("Settling what a crash cut short") { coordinator.serialized { intents.recover(it) } }
            coordinator.rescan().also { afterRescan(it) }
        }

    /**
     * What follows every rescan that succeeded, this session's own and the one a relink or a bake
     * runs alike ([otherRescans]): its report is the last, a file it deferred as still being
     * written gets a follow-up rescan, the documents it found without OCR are queued for it, and
     * the drains may start.
     */
    private suspend fun afterRescan(report: ScanReport) {
        scanReports.value = report
        report.retryAfterMillis?.let { scheduleSettleRescan(it) }
        ocr.reconcileAfterRescan()
        // The index knows the library's documents and has their stored text: from here on a drain
        // may take a document without a row for one that is gone, so the drains may start.
        rescanned.complete(Unit)
    }

    // The one pending follow-up rescan for files a scan deferred as still being written. A file
    // can finish without another watch event.
    private val settleRescanLock = Mutex()
    private var settleRescan: Job? = null

    private suspend fun scheduleSettleRescan(afterMillis: Long) {
        settleRescanLock.withLock {
            settleRescan?.cancel()
            settleRescan =
                lifetime.scope.launch {
                    delay(afterMillis + SETTLE_RESCAN_MARGIN_MS)
                    // Cleared first: the rescan below may schedule the next one.
                    settleRescanLock.withLock { settleRescan = null }
                    log.runLogged("Follow-up rescan") { backgroundRescan() }
                }
        }
    }

    override suspend fun importPdf(
        source: ExternalSource,
        suggestedName: String,
    ): ImportOutcome =
        owned {
            importing { importService.importPdf(source, suggestedName) }
                .let { fillEInvoiceFields(it) }
        }

    override suspend fun holdsDocument(docId: String): Boolean =
        owned {
            val row = db.documentDao().getByDocId(docId)
            row != null && row.isLive && fs.holdsDocument(row)
        }

    /** Import a PDF held in memory; see [IngestFacade.importPdfBytes]. Email has its own way in, [mailSink]. */
    override suspend fun importPdfBytes(
        bytes: ByteArray,
        suggestedName: String,
    ): ImportOutcome =
        owned {
            importing { importService.importBytes(bytes, suggestedName) }
                .let { fillEInvoiceFields(it) }
        }

    /**
     * Fill a freshly imported document's blank fields from an embedded structured e-invoice, while
     * the library's E-invoice fields setting is on. Only a compatible blank field is written, so a
     * value somebody else already wrote wins, and only an import does this: a rescan never re-applies
     * it. The [FieldKeys.EINVOICE] marker is written only with a value it filled or held.
     *
     * With [holdForReview] (an email's attachment, which anybody can send) nothing is filled: the
     * values wait on the processing queue for the user's review ([AiEditQueue.holdForReview]).
     *
     * A failure is logged; the import stands either way. The outcome's path is re-read because
     * filling fields can trigger the storage-path rule, which may have moved the file after the
     * import placed it.
     */
    private suspend fun fillEInvoiceFields(
        outcome: ImportOutcome,
        holdForReview: Boolean = false,
    ): ImportOutcome {
        val imported = outcome as? ImportOutcome.Imported ?: return outcome
        if (!fieldRegistry.eInvoiceFieldsOn()) return outcome
        // By its id: the path can hold an email's subject or a document's title.
        log.runLogged("Reading the e-invoice of document ${imported.docId}") {
            val bytes = fs.readDocument(imported.relPath, imported.docId) ?: return@runLogged
            val invoice = EInvoiceDetector.detect(deps.pdfEngine, bytes) ?: return@runLogged
            val correspondents =
                fieldRegistry.distinctValues(FieldKeys.CORRESPONDENT, KNOWN_CORRESPONDENTS_LIMIT).first()
            val values = invoice.documentFields(correspondents)
            val marker = FieldKeys.EINVOICE to invoice.format.wire
            if (holdForReview) {
                val held = writer.fillableExtracted(imported.docId, values)
                if (held.isEmpty()) return@runLogged
                aiEditQueue.holdForReview(imported.docId, held)
                writer.fillExtracted(imported.docId, mapOf(marker))
            } else {
                writer.fillExtracted(imported.docId, values, marker)
            }
        }
        val currentPath =
            db
                .documentDao()
                .getByDocId(imported.docId)
                ?.relPath ?: return imported
        return imported.copy(relPath = currentPath)
    }

    override suspend fun importImagesAsPdf(
        images: List<ByteArray>,
        suggestedName: String,
    ): ImportOutcome =
        owned {
            val pdf =
                runCatchingCancellable { deps.pdfEngine.imagesToPdf(images) }.getOrElse {
                    log.warn("Making a PDF of ${images.size} images failed", it)
                    return@owned ImportOutcome.Failed(ImportFailure.UNREADABLE_IMAGES)
                }
            importing { importService.importBytes(pdf, suggestedName) }
        }

    /**
     * Run one import, turning what can go wrong with the file into an [ImportFailure]. The failure is
     * logged without the file's name, which can be an email's subject or a document's title.
     */
    private inline fun importing(import: () -> ImportResult): ImportOutcome =
        runCatchingCancellable(import).fold(
            onSuccess = ::map,
            onFailure = { failure ->
                when (failure) {
                    is EmptyImportException -> {
                        ImportOutcome.Failed(ImportFailure.EMPTY_FILE)
                    }

                    is SupersededImportException -> {
                        ImportOutcome.Failed(ImportFailure.SUPERSEDED)
                    }

                    else -> {
                        log.warn("Importing a file failed", failure)
                        ImportOutcome.Failed(ImportFailure.COPY_FAILED)
                    }
                }
            },
        )

    override fun start() {
        lifetime.checkOpen()
        if (started) return
        started = true
        val scope = lifetime.scope

        // Each collector below is logged when it fails rather than left to the scope, which has no
        // handler: on Android an uncaught failure ends the process.
        scope.launch { log.runLogged("Watching the OCR queue") { ocr.watchQueue() } }
        // A file the OCR drain read no longer matches its hash: rescan once it has settled.
        scope.launch { staleFiles.consumeEach { scheduleSettleRescan(WriteSettle.QUIET_MILLIS) } }
        // A relink or a bake rescans under the journal's lock itself: what follows is the same.
        scope.launch {
            otherRescans.consumeEach { report -> log.runLogged("Following up a rescan") { afterRescan(report) } }
        }

        // Automatic AI enrichment and queued edit runs are NOT driven by an observer of their
        // queue tables. Such an observer cannot distinguish new work from a failed row being
        // rescheduled, or a run's document getting its suggestion — the rows change without the
        // row count moving — so it would either loop the drain back into an endpoint that just
        // failed, or, once filtered to changes only, silently drop a kick whenever a delete and an
        // insert coalesce into one refresh at the same count. Instead each queue kicks its own
        // drain when it records new work (see drainedQueue), and time-based retries come from the
        // maintenance tick below.
        //
        // These kicks resume whatever survived the last run: a killed process, an endpoint that
        // was down, a run left half-suggested. Each costs a single query when its queue is empty,
        // once the initial rescan below has let the drains start (see openSession).
        work.kickAll()

        // Email import: follows the account setting and polls while this session is open. The
        // first check runs at once; closing the library cancels the loop, so nothing imports from
        // a closed app.
        mailService.start()

        // Journal changes are routed apart from PDFs, so journal sync never scans or hashes PDFs. An
        // event that cannot be read is logged and passed over: one event never ends the watch. A
        // watch the platform cannot give (the JVM's watch service out of inotify instances) is
        // logged and stays off; the periodic reconcile below still runs.
        scope.launch {
            log.runLogged("Watching the library") {
                fs
                    .watch()
                    .mapNotNull { event ->
                        log.runLogged(
                            "Reading the change at ${sensitive(event.relPath, DOCUMENT)}",
                        ) { watchAction(event, deviceId) }
                    }.settled(timeSource = deps.timeSource)
                    .collect { act(it) }
            }
        }

        // Initial rescan. Ended either way, a session closed under it included, for awaitInitialRescan.
        scope
            .launch { log.runLogged("Initial rescan") { backgroundRescan() } }
            .invokeOnCompletion { initialRescanEnded.complete(Unit) }

        // The documents' creation dates, read from their PDFs once the initial rescan has listed them.
        scope.launch {
            rescanned.await()
            log.runLogged("Reading the documents' creation dates") { creationDates.follow() }
        }

        // Another device's rule list arrives as a journal setting; the rules table only caches it.
        scope.launch {
            coordinator.settingFlow(LibrarySettingKeys.AUTO_MATCH_RULES).collect {
                log.runLogged("Caching the auto-match rules") { ruleSource.mirror() }
            }
        }

        // Cloud sync's own schedule: a cheap due-check per minute against the configured interval,
        // plus the debounced "something changed" requests the watch below files.
        syncService?.start(scope)

        // Watch services and sync providers may omit events. This reconciliation reads only the
        // metadata directory and skips unchanged source fingerprints; it never walks PDFs.
        scope.launch {
            while (isActive) {
                delay(METADATA_RECONCILIATION_INTERVAL_MS)
                log.runLogged("Periodic metadata reconcile") { coordinator.reconcileMetadata() }
                // An initial rescan that failed keeps every drain at the gate, and on desktop nothing
                // else rescans until the library folder changes (Android rescans on every resume).
                if (!rescanned.isCompleted) {
                    log.runLogged("Retrying the initial rescan") { backgroundRescan() }
                }
                // OCR retries, enrichment rows and edit runs become due by the passage of time,
                // which no Room flow can observe; this tick is what actually retries a backed-off
                // one.
                work.kickAll()
            }
        }
    }

    /** Carry out one [WatchAction] of the folder watch; a failure is logged, never thrown. */
    private suspend fun act(action: WatchAction) {
        when (action) {
            WatchAction.Ignore -> {}

            // A remote OCR-engine override it folds in is re-selected by the ReconcileOcr that
            // settled() holds for it, once per burst.
            // A new journal object (this device's own edit, or one a folder syncer dropped in) is
            // exactly what the cloud remote is waiting for.
            is WatchAction.IngestObject -> {
                log.runLogged("Journal object ingest") { coordinator.ingestObject(action.relPath) }
                syncService?.requestSoon()
            }

            WatchAction.ReconcileJournal -> {
                log.runLogged("Metadata reconcile") { coordinator.reconcileMetadata() }
                log.runLogged("OCR sidecar reconcile") { ocrPipeline.reconcileSidecars() }
                syncService?.requestSoon()
            }

            WatchAction.ReconcileOcr -> {
                log.runLogged("OCR sidecar reconcile") { ocrPipeline.reconcileSidecars() }
            }

            WatchAction.Rescan -> {
                // The rescan reconciles the journal first itself (JournalCoordinator.rescan).
                log.runLogged("Watch-triggered rescan") { backgroundRescan() }
            }
        }
    }

    override suspend fun awaitInitialRescan(): Boolean {
        initialRescanEnded.await()
        return rescanned.isCompleted
    }

    /**
     * A rescan the session runs itself: at start, for a change in the folder, after a file settled.
     * Then every queue is kicked, as the rescan may have lifted a write block the AI drains wait out
     * or settled a file an OCR run waited for, a cloud sync pass is asked for soon, this device's
     * acknowledgment record is written when it has something new to say, whether every device reads
     * the keep store is read again ([KeepGate]), and the trash is purged.
     */
    private suspend fun backgroundRescan() {
        rescan()
        work.kickAll()
        syncService?.requestSoon()
        log.runLogged("Writing this device's acknowledgment record") {
            coordinator.serialized { ackRecords.publish() }
        }
        log.runLogged("Checking whether every device reads the keep store") { keepGate.refresh() }
        trashPurge.purgeExpired()
    }

    /**
     * Stop everything the session runs and release what it holds open (its coordinator, its
     * endpoint client), for good: see [SessionLifetime.close], which is not cancellable either. The
     * databases stay the host's, to close once this returns.
     */
    override suspend fun close() = lifetime.close()

    private fun map(result: ImportResult): ImportOutcome =
        when (result) {
            is ImportResult.Imported -> ImportOutcome.Imported(result.docId, result.relPath)
            is ImportResult.Duplicate -> ImportOutcome.Duplicate(result.existingDocId, result.existingPath)
        }

    companion object {
        private const val METADATA_RECONCILIATION_INTERVAL_MS = 15L * 60L * 1000L

        /** Slack past a deferred file's settle time, so the follow-up does not land just short. */
        private const val SETTLE_RESCAN_MARGIN_MS = 500L

        /** Most correspondents an e-invoice's parties are matched against: more than a library names. */
        private const val KNOWN_CORRESPONDENTS_LIMIT = 10_000
    }
}
