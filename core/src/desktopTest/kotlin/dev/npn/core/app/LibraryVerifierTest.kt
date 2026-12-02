package dev.npn.core.app

import dev.npn.core.db.DocumentEntity
import dev.npn.core.db.missingSentinel
import dev.npn.core.fs.KeepStore
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.TempFileSweep
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.index.AckRecord
import dev.npn.core.index.AckRecords
import dev.npn.core.journal.JournalPaths
import dev.npn.core.sim.FsMethod
import dev.npn.core.sim.InMemoryLibraryFileSystem
import dev.npn.core.sim.SimFaultException
import dev.npn.core.sim.SimFaults
import dev.npn.core.sync.JournalDocView
import dev.npn.core.util.EpochClock
import dev.npn.core.util.NpnJson
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Verify library: what it finds, in both the document folder and the journal object store. */
class LibraryVerifierTest {
    private class Fixture(
        val fs: InMemoryLibraryFileSystem,
        over: LibraryFileSystem = fs,
    ) {
        val verifier =
            LibraryVerifier(
                over,
                EpochClock { NOW },
            )
    }

    private fun fixture(faults: SimFaults = SimFaults()): Fixture =
        Fixture(InMemoryLibraryFileSystem(now = { NOW }, faults = faults))

    private fun row(
        bytes: ByteArray,
        relPath: String = "Invoice.pdf",
        size: Long = bytes.size.toLong(),
        docId: String = sha256Bytes(bytes),
    ) = DocumentEntity(
        docId = docId,
        relPath = relPath,
        fileName = NpnPaths.fileName(relPath),
        size = size,
        mtime = 1_700_000_000_000L,
    )

    /** A document the journal shows, meant to be at [intendedPath]. */
    private fun shown(intendedPath: String?) = JournalDocView(intendedPath, deleted = false, trashed = false)

    private fun objectPath(bytes: ByteArray): String = JournalPaths.objectPath(sha256Bytes(bytes))

    /**
     * The index's [rows] and the fold's [folded] documents as a check reads them; [moved] is what a
     * fresh read of a document says once the walk is done, as a concurrent move or trash leaves it.
     */
    private class Source(
        var rows: List<DocumentEntity>,
        val sources: List<String>,
        var folded: Map<String, JournalDocView>,
        val held: Set<String> = emptySet(),
    ) : VerificationSource {
        var rereads = 0

        override suspend fun expectedDocuments(): List<ExpectedDocument> {
            val byId = rows.associateBy { it.docId }
            return (byId.keys + folded.keys).mapNotNull { ExpectedDocument.of(it, byId[it], folded[it]) }
        }

        override suspend fun expectedDocument(docId: String): ExpectedDocument? {
            rereads++
            return ExpectedDocument.of(docId, rows.firstOrNull { it.docId == docId }, folded[docId])
        }

        override suspend fun appliedSources(): List<String> = sources

        override suspend fun unheldSources(
            gone: List<String>,
            listed: Set<String>,
        ): Set<String> = gone.filterTo(HashSet()) { it !in held }
    }

    private suspend fun LibraryVerifier.run(
        rows: List<DocumentEntity>,
        sources: List<String> = emptyList(),
        folded: Map<String, JournalDocView> = emptyMap(),
        held: Set<String> = emptySet(),
        onProgress: (LibraryVerificationProgress) -> Unit = {},
    ): LibraryVerificationReport = verify(Source(rows, sources, folded, held), onProgress)

    @Test
    fun aCleanLibraryHasNoProblems() =
        runTest {
            val f = fixture()
            val bytes = "a clean document".encodeToByteArray()
            f.fs.writeBytesOnce("Invoice.pdf", bytes)
            val objectBytes = "{}".encodeToByteArray()
            f.fs.writeBytesOnce(objectPath(objectBytes), objectBytes)

            val report = f.verifier.run(rows = listOf(row(bytes)), sources = listOf(objectPath(objectBytes)))

            report.ok shouldBe true
            report.documentsChecked shouldBe 1
            report.objectsChecked shouldBe 1
            report.problems.shouldBeEmpty()
        }

    @Test
    fun aMissingDocumentFileIsReportedWithItsName() =
        runTest {
            val f = fixture()
            val bytes = "never written".encodeToByteArray()

            val report = f.verifier.run(listOf(row(bytes)))

            report.documentProblems.single().kind shouldBe VerificationProblemKind.DOCUMENT_MISSING
            report.documentProblems.single().docId shouldBe sha256Bytes(bytes)
            report.documentProblems.single().fileName shouldBe "Invoice.pdf"
        }

    @Test
    fun knownMissingDocumentsAreTheirOwnResultNamedByTheirLibraryPath() =
        runTest {
            val f = fixture()
            val known = row("known missing".encodeToByteArray(), relPath = "Taxes/2024.pdf").copy(missing = true)
            // A row whose path another document took waits at its sentinel; the journal still knows
            // where it belongs, and the report names that, never the internal name.
            val parked =
                row("parked missing".encodeToByteArray()).let {
                    it.copy(relPath = missingSentinel(it.docId), missing = true)
                }
            val newlyMissing = row("newly missing".encodeToByteArray(), relPath = "New.pdf")

            val progress = mutableListOf<LibraryVerificationProgress>()
            val report =
                f.verifier.run(
                    listOf(known, parked, newlyMissing),
                    folded = mapOf(parked.docId to shown("Archive/Parked.pdf")),
                    onProgress = progress::add,
                )

            report.ok shouldBe false
            report.documentsChecked shouldBe 3
            report.documentProblems.map { it.docId } shouldContainExactly listOf(newlyMissing.docId)
            report.documentProblems.single().kind shouldBe VerificationProblemKind.DOCUMENT_MISSING
            report.knownMissing.map { it.relPath } shouldContainExactly listOf("Archive/Parked.pdf", "Taxes/2024.pdf")
            report.knownMissing.all { it.openable } shouldBe true
            report.problems.none { it.relPath.orEmpty().startsWith("${NpnPaths.NPN_DIR}/") } shouldBe true
            progress.first() shouldBe LibraryVerificationProgress(VerificationPhase.DOCUMENTS, 0, 3)
        }

    @Test
    fun aKnownMissingDocumentWhoseFileIsBackIsNoProblem() =
        runTest {
            val f = fixture()
            val bytes = "back again".encodeToByteArray()
            f.fs.writeBytesOnce("Back.pdf", bytes)

            val report = f.verifier.run(listOf(row(bytes, relPath = "Back.pdf").copy(missing = true)))

            report.ok shouldBe true
        }

    @Test
    fun aDocumentTheJournalShowsIsExpectedEvenWhenTheIndexLostItsRow() =
        runTest {
            val f = fixture()
            val lost = sha256Bytes("lost with its row".encodeToByteArray())
            val untitled = sha256Bytes("lost, no path".encodeToByteArray())
            val here = "still here".encodeToByteArray()
            f.fs.writeBytesOnce("Filed/Here.pdf", here)

            val report =
                f.verifier.run(
                    rows = emptyList(),
                    folded =
                        mapOf(
                            lost to shown("Filed/Lost.pdf"),
                            untitled to shown(null),
                            sha256Bytes(here) to shown("Filed/Here.pdf"),
                            "trashed" to JournalDocView(null, deleted = false, trashed = true),
                        ),
                )

            report.documentsChecked shouldBe 3
            report.documentProblems.map { it.kind }.toSet() shouldBe setOf(VerificationProblemKind.DOCUMENT_MISSING)
            report.documentProblems.associate { it.docId to (it.relPath to it.fileName) } shouldBe
                mapOf(lost to ("Filed/Lost.pdf" to "Lost.pdf"), untitled to (null to null))
            report.documentProblems.none { it.openable } shouldBe true
        }

    @Test
    fun aDocumentTheJournalHidesIsNotExpectedWhateverItsRowSays() =
        runTest {
            val f = fixture()
            val superseded = row("the old version".encodeToByteArray(), relPath = "Old.pdf")

            val report =
                f.verifier.run(
                    rows = listOf(superseded),
                    folded =
                        mapOf(
                            superseded.docId to
                                JournalDocView(
                                    null,
                                    deleted = false,
                                    trashed = false,
                                    supersededBy = "new",
                                ),
                        ),
                )

            report.ok shouldBe true
            report.documentsChecked shouldBe 0
        }

    @Test
    fun aDocumentMovedDuringTheWalkIsCheckedWhereItIsNow() =
        runTest {
            val f = fixture()
            val bytes = "moved while checked".encodeToByteArray()
            val before = row(bytes, relPath = "Inbox/Scan.pdf")
            // The walk lists the folder once the file has moved, and reads the row from before.
            f.fs.writeBytesOnce("Filed/Scan.pdf", bytes)
            val source = Source(listOf(before), emptyList(), emptyMap())
            val moved = before.copy(relPath = "Filed/Scan.pdf", fileName = "Scan.pdf")

            val report =
                f.verifier.verify(source) { progress ->
                    if (progress.phase == VerificationPhase.DOCUMENTS && progress.done == 1) source.rows = listOf(moved)
                }

            source.rereads shouldBe 1
            report.ok shouldBe true
        }

    @Test
    fun aDocumentTrashedDuringTheWalkIsNoProblem() =
        runTest {
            val f = fixture()
            val doc = row("trashed while checked".encodeToByteArray())
            val source = Source(listOf(doc), emptyList(), emptyMap())

            val report =
                f.verifier.verify(source) { progress ->
                    if (progress.phase == VerificationPhase.DOCUMENTS && progress.done == 1) {
                        source.folded = mapOf(doc.docId to JournalDocView(null, deleted = false, trashed = true))
                    }
                }

            report.ok shouldBe true
        }

    @Test
    fun aFileOfTheWrongSizeIsASizeMismatchAndIsNotHashed() =
        runTest {
            val f = fixture()
            val bytes = "abcdef".encodeToByteArray()
            f.fs.writeBytesOnce("Invoice.pdf", bytes)
            val faults = f.fs.faults
            // Any hash would be a second finding; the size already proves the file is not the document's.
            faults.arm(SimFaults.Rule(FsMethod.SHA256, "Invoice.pdf", SimFaults.Point.BEFORE, 1))

            val report = f.verifier.run(listOf(row(bytes, size = bytes.size + 5L)))

            val problem = report.documentProblems.single()
            problem.kind shouldBe VerificationProblemKind.DOCUMENT_SIZE_MISMATCH
            problem.expectedSize shouldBe bytes.size + 5L
            problem.actualSize shouldBe bytes.size.toLong()
        }

    @Test
    fun bytesThatAreNotTheDocumentsAreAHashMismatch() =
        runTest {
            val f = fixture()
            val expected = "the document's bytes".encodeToByteArray()
            val other = "someone else's".encodeToByteArray()
            f.fs.writeBytesOnce("Invoice.pdf", other)

            val report = f.verifier.run(listOf(row(expected, size = other.size.toLong())))

            val problem = report.documentProblems.single()
            problem.kind shouldBe VerificationProblemKind.DOCUMENT_HASH_MISMATCH
            problem.expectedHash shouldBe sha256Bytes(expected)
            problem.actualHash shouldBe sha256Bytes(other)
        }

    @Test
    fun anUnreadableDocumentIsReported() =
        runTest {
            val f = fixture()
            val bytes = "cannot be read".encodeToByteArray()
            f.fs.writeBytesOnce("Invoice.pdf", bytes)
            // Once in the walk and once more in the re-check before the report.
            f.fs.faults.arm(SimFaults.Rule(FsMethod.SHA256, "Invoice.pdf", SimFaults.Point.BEFORE, 2))

            val report = f.verifier.run(listOf(row(bytes)))

            report.documentProblems.single().kind shouldBe VerificationProblemKind.DOCUMENT_UNREADABLE
        }

    @Test
    fun aReadThatFailsOnceIsNoProblemOnceTheRecheckReadsIt() =
        runTest {
            val f = fixture()
            val bytes = "read on the second try".encodeToByteArray()
            f.fs.writeBytesOnce("Invoice.pdf", bytes)
            f.fs.faults.arm(SimFaults.Rule(FsMethod.SHA256, "Invoice.pdf", SimFaults.Point.BEFORE, 1))

            f.verifier.run(listOf(row(bytes))).ok shouldBe true
        }

    @Test
    fun aTamperedJournalObjectIsAHashMismatch() =
        runTest {
            val f = fixture()
            val expected = "{\"event\":1}".encodeToByteArray()
            val tampered = "{\"event\":2}".encodeToByteArray()
            val path = objectPath(expected)
            f.fs.writeBytesOnce(path, tampered)

            val report = f.verifier.run(rows = emptyList(), sources = listOf(path))

            val problem = report.objectProblems.single()
            problem.kind shouldBe VerificationProblemKind.OBJECT_HASH_MISMATCH
            problem.relPath shouldBe path
            problem.expectedHash shouldBe sha256Bytes(expected)
            problem.actualHash shouldBe sha256Bytes(tampered)
        }

    @Test
    fun aFileTheJournalCannotReadAsAnObjectIsOrphaned() =
        runTest {
            val f = fixture()
            f.fs.writeBytesOnce(".npn/journal/objects-v2-aa/not-an-object.jsonl", "{}".encodeToByteArray())

            val report = f.verifier.run(rows = emptyList())

            report.objectProblems.single().kind shouldBe VerificationProblemKind.OBJECT_ORPHANED
        }

    @Test
    fun conflictCopiesAreHashChecked() =
        runTest {
            val f = fixture()
            val bytes = "{}".encodeToByteArray()
            val canonical = objectPath(bytes)
            val copy = canonical.removeSuffix(".jsonl") + " (conflicted copy laptop).jsonl"
            f.fs.writeBytesOnce(copy, "bad".encodeToByteArray())

            val report = f.verifier.run(rows = emptyList())

            report.objectProblems.single().kind shouldBe VerificationProblemKind.OBJECT_HASH_MISMATCH
            report.objectsChecked shouldBe 1
        }

    @Test
    fun anObjectTheIndexAppliedButTheStoreLostIsMissing() =
        runTest {
            val f = fixture()
            val lost = "b".repeat(64)

            val report = f.verifier.run(rows = emptyList(), sources = listOf(JournalPaths.objectPath(lost)))

            val problem = report.objectProblems.single()
            problem.kind shouldBe VerificationProblemKind.OBJECT_MISSING
            problem.relPath shouldBe JournalPaths.objectPath(lost)
        }

    @Test
    fun aGoneSourceWhoseEventsAnotherHoldsIsNotMissing() =
        runTest {
            val f = fixture()
            val copy =
                JournalPaths.objectPath("b".repeat(64)).removeSuffix(".jsonl") +
                    ".sync-conflict-20260101-000000-ABC.jsonl"
            val lost = JournalPaths.objectPath("c".repeat(64))

            val report = f.verifier.run(rows = emptyList(), sources = listOf(copy, lost), held = setOf(copy))

            report.objectProblems.map { it.relPath } shouldContainExactly listOf(lost)
        }

    @Test
    fun aFailedJournalWalkIsReportedOnceAndNotAsThousandsOfMissingObjects() =
        runTest {
            val f = fixture()
            val source = JournalPaths.objectPath("c".repeat(64))
            f.fs.faults.arm(SimFaults.Rule(FsMethod.LIST_UNDER, NpnPaths.JOURNAL_DIR, SimFaults.Point.BEFORE, 1))

            val report = f.verifier.run(rows = emptyList(), sources = listOf(source))

            report.storeProblems.single().kind shouldBe VerificationProblemKind.STORE_UNREADABLE
            report.objectProblems.shouldBeEmpty()
            report.objectsChecked shouldBe 0
        }

    @Test
    fun aFolderAtADocumentsPathIsNotAFileNotASizeMismatch() =
        runTest {
            val f = fixture()
            val bytes = "a document".encodeToByteArray()
            f.fs.writeBytesOnce("Lease.pdf/inside.pdf", bytes)
            val row = row(bytes, relPath = "Lease.pdf")

            val report = f.verifier.run(listOf(row))

            report.documentProblems.single().kind shouldBe VerificationProblemKind.DOCUMENT_NOT_A_FILE
        }

    @Test
    fun anUnreadableJournalObjectIsReported() =
        runTest {
            val f = fixture()
            val bytes = "{}".encodeToByteArray()
            val path = objectPath(bytes)
            f.fs.writeBytesOnce(path, bytes)
            f.fs.faults.arm(SimFaults.Rule(FsMethod.SHA256, path, SimFaults.Point.BEFORE, 1))

            val report = f.verifier.run(rows = emptyList())

            report.objectProblems.single().kind shouldBe VerificationProblemKind.OBJECT_UNREADABLE
            report.objectsChecked shouldBe 1
        }

    @Test
    fun theAppsOwnStagingFileIsNotAnOrphan() =
        runTest {
            val f = fixture()
            val hash = "d".repeat(64)
            f.fs.writeBytesOnce(JournalPaths.stagingPath(hash, "install", "nonce"), "{}".encodeToByteArray())

            val report = f.verifier.run(rows = emptyList())

            report.problems.shouldBeEmpty()
        }

    @Test
    fun anObjectStoreOfANewerBuildIsNoDamage() =
        runTest {
            val f = fixture()
            val hash = "e".repeat(64)
            f.fs.writeBytesOnce(".npn/journal/objects-v3-${hash.take(2)}/$hash.jsonl", "{}".encodeToByteArray())

            val report = f.verifier.run(rows = emptyList())

            report.problems.shouldBeEmpty()
            report.objectsChecked shouldBe 1
        }

    @Test
    fun aFileBesideTheBucketsIsNoObjectAndNoDamage() =
        runTest {
            val f = fixture()
            f.fs.writeBytesOnce("${NpnPaths.JOURNAL_DIR}/README.txt", "notes".encodeToByteArray())

            val report = f.verifier.run(rows = emptyList())

            report.problems.shouldBeEmpty()
        }

    @Test
    fun progressWalksBothPhasesAndEndsAtTheirTotals() =
        runTest {
            val f = fixture()
            val bytes = "a document".encodeToByteArray()
            f.fs.writeBytesOnce("Invoice.pdf", bytes)
            val objectBytes = "{}".encodeToByteArray()
            f.fs.writeBytesOnce(objectPath(objectBytes), objectBytes)

            val progress = mutableListOf<LibraryVerificationProgress>()
            f.verifier.run(listOf(row(bytes)), onProgress = progress::add)

            progress.first() shouldBe LibraryVerificationProgress(VerificationPhase.DOCUMENTS, 0, 1)
            progress.last { it.phase == VerificationPhase.DOCUMENTS }.done shouldBe 1
            progress.last { it.phase == VerificationPhase.OBJECTS } shouldBe
                LibraryVerificationProgress(VerificationPhase.OBJECTS, 1, 1)
        }

    @Test
    fun cancellationStopsTheWalk() =
        runTest {
            val f = fixture()
            f.fs.writeBytesOnce("Invoice.pdf", "a document".encodeToByteArray())

            assertFailsWith<CancellationException> {
                f.verifier.run(rows = listOf(row("a document".encodeToByteArray()))) {
                    throw CancellationException("stop")
                }
            }
        }

    @Test
    fun aFailedDocumentWalkIsReportedOnceAndTheObjectStoreIsStillChecked() =
        runTest {
            val f = fixture()
            val bytes = "{}".encodeToByteArray()
            f.fs.writeBytesOnce(objectPath(bytes), bytes)
            f.fs.faults.arm(SimFaults.Rule(FsMethod.LIST_INDEXABLE, null, SimFaults.Point.BEFORE, 1))

            val report = f.verifier.run(rows = listOf(row("a document".encodeToByteArray())))

            report.problems
                .map { it.kind } shouldContainExactly
                listOf(VerificationProblemKind.STORE_UNREADABLE)
            report.objectsChecked shouldBe 1
        }

    // ---- the keep store and the acknowledgment records ---------------------------------------------

    private fun keepPath(
        bytes: ByteArray,
        episode: Long = 1L,
    ) = NpnPaths.Keep.path(sha256Bytes(bytes), episode)

    private fun ackBytes(
        device: String,
        n: Long,
    ): ByteArray =
        NpnJson.Persisted
            .encodeToString(AckRecord.serializer(), AckRecord(device = device, n = n, atMillis = NOW))
            .encodeToByteArray()

    /** Every file the fixture's folder holds, so a test can show a check took nothing. */
    private suspend fun Fixture.everyFile(): Set<String> =
        fs.listAllUnder("").filter { !it.isDirectory }.mapTo(HashSet()) { it.relPath }

    @Test
    fun aKeepStoreEntryIsCheckedAgainstTheHashInItsName() =
        runTest {
            val f = fixture()
            val kept = "a trashed document".encodeToByteArray()
            f.fs.writeBytesOnce(keepPath(kept), kept)
            // Bytes other than its name's: no restore may take them for the document.
            val damaged = keepPath("the bytes its name claims".encodeToByteArray(), episode = 2L)
            f.fs.writeBytesOnce(damaged, "other bytes".encodeToByteArray())

            val progress = mutableListOf<LibraryVerificationProgress>()
            val report = f.verifier.run(rows = emptyList(), onProgress = progress::add)

            report.keptChecked shouldBe 2
            report.keepProblems.map { it.kind to it.relPath } shouldContainExactly
                listOf(VerificationProblemKind.KEEP_HASH_MISMATCH to damaged)
            report.keepProblems.single().actualHash shouldBe sha256Bytes("other bytes".encodeToByteArray())
            report.objectProblems.shouldBeEmpty()
            progress.last { it.phase == VerificationPhase.KEEP } shouldBe
                LibraryVerificationProgress(VerificationPhase.KEEP, 2, 2)
        }

    /**
     * A PDF in the keep store named as no entry is reported; a copy into it that never got published,
     * however old, is the temporary-file sweep's, and what another tool or the system puts there is
     * no finding either. Nothing is removed.
     */
    @Test
    fun keepStoreLeftoversAreReportedAndKept() =
        runTest {
            val f = fixture()
            val sha = sha256Bytes("kept".encodeToByteArray())
            val bucket = NpnPaths.Keep.dir(sha)
            val stale = "$bucket/${NpnPaths.Temp.journalStagingName(sha, "installation", "old")}"
            f.fs.externalWriteAtomic(
                stale,
                "half a copy".encodeToByteArray(),
                mtime =
                    NOW - TempFileSweep.STALE_AFTER_MS - 1,
            )
            f.fs.writeBytesOnce(
                "$bucket/${NpnPaths.Temp.journalStagingName(sha, "installation", "new")}",
                "copying".encodeToByteArray(),
            )
            val misnamed = "$bucket/renamed.pdf"
            f.fs.writeBytesOnce(misnamed, "kept".encodeToByteArray())
            f.fs.writeBytesOnce("$bucket/.DS_Store", "view".encodeToByteArray())
            f.fs.writeBytesOnce("$bucket/.syncthing.$sha-1.pdf.tmp", "arriving".encodeToByteArray())
            val before = f.everyFile()

            val report = f.verifier.run(rows = emptyList())

            report.keepProblems.map { it.kind to it.relPath } shouldContainExactly
                listOf(VerificationProblemKind.KEEP_ORPHANED to misnamed)
            report.keptChecked shouldBe 0
            f.everyFile() shouldBe before
        }

    /**
     * A restore's copy out of the keep store that a failure left behind a moment ago is no finding,
     * though it carries the kept document's old mtime (simulation seeds 20336 and 20395, issue #106).
     */
    @Test
    fun aRestoresCopyLeftBehindJustNowIsNoFinding() =
        runTest {
            val faults = SimFaults()
            val f = fixture(faults)
            val bytes = "a trashed document".encodeToByteArray()
            val sha = sha256Bytes(bytes)
            // Kept two days ago, from a file older still.
            f.fs.externalWriteAtomic("Invoice.pdf", bytes, mtime = NOW - 3 * TempFileSweep.STALE_AFTER_MS)
            val store = KeepStore(f.fs, "installation")
            store.put("Invoice.pdf", sha, episodeMillis = NOW - 2 * TempFileSweep.STALE_AFTER_MS).shouldNotBeNull()
            // The restore's move into place fails, and so does the delete of its copy.
            faults.arm(SimFaults.Rule(FsMethod.MOVE, "Restored.pdf", SimFaults.Point.BEFORE, 1))
            faults.arm(SimFaults.Rule(FsMethod.DELETE, NpnPaths.Keep.dir(sha) + "/.", SimFaults.Point.BEFORE, 1))
            assertFailsWith<SimFaultException> { store.materialize(sha, "Restored.pdf") }
            f.fs.listAllUnder(NpnPaths.Keep.dir(sha)).count { it.name.endsWith(NpnPaths.Temp.PART) } shouldBe 1

            val report = f.verifier.run(rows = emptyList())

            report.keepProblems.shouldBeEmpty()
        }

    @Test
    fun anUnreadableKeepEntryIsReportedButOneTakenDuringTheWalkIsNot() =
        runTest {
            val faults = SimFaults()
            val fs = InMemoryLibraryFileSystem(now = { NOW }, faults = faults)
            val unreadable = keepPath("unreadable".encodeToByteArray())
            val purged = keepPath("purged".encodeToByteArray())
            fs.writeBytesOnce(unreadable, "unreadable".encodeToByteArray())
            fs.writeBytesOnce(purged, "purged".encodeToByteArray())
            faults.arm(SimFaults.Rule(FsMethod.SHA256, unreadable, SimFaults.Point.BEFORE, 1))
            // The purge takes this entry between the listing and its hash.
            val purging =
                object : LibraryFileSystem by fs {
                    override suspend fun sha256(relPath: String): String {
                        if (relPath == purged) {
                            fs.delete(relPath)
                            throw IOException("gone")
                        }
                        return fs.sha256(relPath)
                    }
                }

            val report = Fixture(fs, purging).verifier.run(rows = emptyList())

            report.keepProblems.map { it.kind to it.relPath } shouldContainExactly
                listOf(VerificationProblemKind.KEEP_UNREADABLE to unreadable)
        }

    @Test
    fun anAckRecordThatDoesNotDecodeOrIsNotTheRecordItsNameSaysIsReported() =
        runTest {
            val f = fixture()
            f.fs.writeBytesOnce(AckRecords.path("device-a", 1), ackBytes("device-a", 1))
            val garbled = AckRecords.path("device-a", 2)
            f.fs.writeBytesOnce(garbled, "{\"device\": ".encodeToByteArray())
            // Record 3's bytes under record 4's name: no device would take it for either.
            val misplaced = AckRecords.path("device-a", 4)
            f.fs.writeBytesOnce(misplaced, ackBytes("device-a", 3))
            val unreadable = AckRecords.path("device-b", 1)
            f.fs.writeBytesOnce(unreadable, ackBytes("device-b", 1))
            f.fs.faults.arm(SimFaults.Rule(FsMethod.READ, unreadable, SimFaults.Point.BEFORE, 1))
            // A record still being published, and a file beside the records that names none.
            f.fs.writeBytesOnce(
                "${NpnPaths.ACKS_DIR}/device-a/${NpnPaths.Temp.markerStagingName("installation", "n")}",
                "{".encodeToByteArray(),
            )
            f.fs.writeBytesOnce("${NpnPaths.ACKS_DIR}/README.txt", "notes".encodeToByteArray())
            val before = f.everyFile()

            val progress = mutableListOf<LibraryVerificationProgress>()
            val report = f.verifier.run(rows = emptyList(), onProgress = progress::add)

            report.acksChecked shouldBe 4
            report.ackProblems.map { it.kind to it.relPath } shouldContainExactly
                listOf(
                    VerificationProblemKind.ACK_INVALID to garbled,
                    VerificationProblemKind.ACK_INVALID to misplaced,
                    VerificationProblemKind.ACK_UNREADABLE to unreadable,
                )
            report.ackProblems.all { it.kind.area == VerificationArea.ACKS } shouldBe true
            progress.last() shouldBe LibraryVerificationProgress(VerificationPhase.ACKS, 4, 4)
            f.everyFile() shouldBe before
        }

    @Test
    fun aKeepStoreThatCannotBeListedIsReportedOnceAndTheRecordsAreStillChecked() =
        runTest {
            val f = fixture()
            f.fs.writeBytesOnce(keepPath("kept".encodeToByteArray()), "kept".encodeToByteArray())
            f.fs.writeBytesOnce(AckRecords.path("device-a", 1), ackBytes("device-a", 1))
            f.fs.faults.arm(SimFaults.Rule(FsMethod.LIST_UNDER, NpnPaths.KEEP_DIR, SimFaults.Point.BEFORE, 1))

            val report = f.verifier.run(rows = emptyList())

            report.storeProblems.map { it.relPath } shouldContainExactly listOf(NpnPaths.KEEP_DIR)
            report.keepProblems.shouldBeEmpty()
            report.keptChecked shouldBe 0
            report.acksChecked shouldBe 1
            report.ok shouldBe false
        }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
