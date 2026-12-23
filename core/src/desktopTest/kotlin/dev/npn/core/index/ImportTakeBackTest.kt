package dev.npn.core.index

import dev.npn.core.db.isLive
import dev.npn.core.fs.BeforeRemovalAt
import dev.npn.core.fs.DocumentCustody
import dev.npn.core.fs.KeepCapability
import dev.npn.core.fs.KeepStore
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.TrashOps
import dev.npn.core.fs.replaceByRename
import dev.npn.core.journal.PendingOp
import dev.npn.core.util.runCatchingCancellable
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * An import that brings a hidden document back is taken back when its return cannot be recorded,
 * whatever ends the attempt: never is the document left live without a record of its return, which
 * the next fold would undo with the import's copy left in the library.
 */
class ImportTakeBackTest {
    private val rig = IndexRig.create()
    private val dao = rig.db.documentDao()

    @AfterTest
    fun teardown() = rig.close()

    /** A caller that goes away while the return is recorded does not cut the import short. */
    @Test
    fun anImportWhoseCallerLeftWhileItsReturnWasRecordedIsTakenBackWhenTheRecordFails() =
        runTest {
            val id = trashed("a.pdf", "alpha")
            val before = dao.getByDocId(id)
            val recording = CompletableDeferred<Unit>()
            val recorded = CompletableDeferred<Boolean>()
            val imports =
                importsOver { _, _ ->
                    recording.complete(Unit)
                    recorded.await()
                }

            val importing =
                launch { runCatchingCancellable { imports.importBytes("alpha".encodeToByteArray(), "a.pdf") } }
            recording.await()
            importing.cancel()
            recorded.completeExceptionally(IllegalStateException("Metadata writes are disabled"))
            importing.join()

            rig.exists("inbox/a.pdf").shouldBeFalse()
            TrashOps(rig.fs).copiesOf(id) shouldHaveSize 1
            dao.getByDocId(id) shouldBe before
        }

    /**
     * A sync tool put a trashed document's bytes back at its path, and an import of them finds them
     * there: it moves nothing. Its return then cannot be recorded. The file there was the user's
     * before the import, so taking the import back leaves it, even with a copy still in the trash.
     */
    @Test
    fun anImportThatFoundTheBytesInPlaceLeavesThatFileWhenItsReturnCannotBeRecorded() =
        runTest {
            val id = trashed("a.pdf", "alpha")
            rig.writePdf("a.pdf", "alpha")
            val before = dao.getByDocId(id)
            val imports = importsOver { _, _ -> error("Metadata writes are disabled") }

            assertFailsWith<IllegalStateException> { imports.importBytes("alpha".encodeToByteArray(), "a.pdf") }

            rig.fs.sha256("a.pdf") shouldBe id
            rig.exists("inbox/a.pdf").shouldBeFalse()
            TrashOps(rig.fs).copiesOf(id) shouldHaveSize 1
            dao.getByDocId(id) shouldBe before
        }

    /**
     * The import moved its copy of a trashed document's bytes into the library, and before its return
     * could be recorded, another process wrote other bytes over that copy. Taking the import back
     * deletes only its own copy, so that file stays.
     */
    @Test
    fun anImportsCopyWrittenOverBeforeItIsTakenBackStays() =
        runTest {
            val id = trashed("a.pdf", "alpha")
            val before = dao.getByDocId(id)
            val imports =
                importsOver { _, relPath ->
                    rig.writePdf(relPath, "written over")
                    error("Metadata writes are disabled")
                }

            assertFailsWith<IllegalStateException> { imports.importBytes("alpha".encodeToByteArray(), "a.pdf") }

            rig.fs.readBytes("inbox/a.pdf").decodeToString() shouldBe "written over"
            TrashOps(rig.fs).copiesOf(id) shouldHaveSize 1
            dao.getByDocId(id) shouldBe before
        }

    /**
     * Bytes the index has no row for, which the journal still hides (trashed on another device
     * before this index ever saw them): the import brings that document back, and a split taking the
     * import back leaves it, file and row, as it does any document an import brought back.
     */
    @Test
    fun anImportTheJournalRecordsAsAReturnIsNotUndone() =
        runTest {
            val imports = importsOver { _, _ -> true }

            val imported =
                imports.importBytes("alpha".encodeToByteArray(), "a.pdf").shouldBeInstanceOf<ImportResult.Imported>()
            imported.broughtBack.shouldBeTrue()
            imports.undoImport(imported)

            rig.fs.sha256(imported.relPath) shouldBe imported.docId
            dao
                .getByDocId(imported.docId)
                .shouldNotBeNull()
                .isLive
                .shouldBeTrue()
        }

    /** A new document's import, which the journal does not hide, is no return: undoing it removes it. */
    @Test
    fun anImportOfNewBytesIsNoReturnAndIsUndone() =
        runTest {
            val imports = importsOver { _, _ -> false }

            val imported =
                imports.importBytes("alpha".encodeToByteArray(), "a.pdf").shouldBeInstanceOf<ImportResult.Imported>()
            imported.broughtBack.shouldBeFalse()
            imports.undoImport(imported)

            rig.exists(imported.relPath).shouldBeFalse()
            dao.getByDocId(imported.docId).shouldBeNull()
        }

    /**
     * A new document's import is taken back, and between the check of its file and the delete, a
     * sync tool renames another device's file into place at that path. The file there is not the
     * import's any more, and stays.
     */
    @Test
    fun aFileASyncToolPutAtAnImportsPathBeforeItWasTakenBackStays() =
        runTest {
            val landing = BeforeRemovalAt("inbox/a.pdf")
            val imports = importsOver(files = landing.over(rig.fs)) { _, _ -> false }
            val imported =
                imports.importBytes("alpha".encodeToByteArray(), "a.pdf").shouldBeInstanceOf<ImportResult.Imported>()
            imported.relPath shouldBe "inbox/a.pdf"
            val newcomer = "another device's new document".encodeToByteArray()
            landing.next = { replaceByRename(rig.libRoot, "inbox/a.pdf", newcomer) }

            imports.undoImport(imported)

            landing.next shouldBe null
            rig.fs.readBytes("inbox/a.pdf") shouldBe newcomer
            rig.fs
                .listAllIndexable()
                .filter { !it.isDirectory }
                .map { it.relPath } shouldContainExactly listOf("inbox/a.pdf")
        }

    /**
     * An import of a trashed document's bytes whose return cannot be recorded is taken back, its
     * copy an extra one beside the trash's. Between the check of that copy and the delete, a sync
     * tool renames another device's file into place at that path. That file stays, and the
     * document's row stays as it was: it does not name a file that holds other bytes.
     */
    @Test
    fun aFileASyncToolPutAtAReturnsPathBeforeItWasTakenBackStays() =
        runTest {
            val id = trashed("a.pdf", "alpha")
            val before = dao.getByDocId(id)
            val landing = BeforeRemovalAt("inbox/a.pdf")
            val newcomer = "another device's new document".encodeToByteArray()
            val imports =
                importsOver(files = landing.over(rig.fs)) { _, relPath ->
                    relPath shouldBe "inbox/a.pdf"
                    landing.next = { replaceByRename(rig.libRoot, relPath, newcomer) }
                    error("Metadata writes are disabled")
                }

            assertFailsWith<IllegalStateException> { imports.importBytes("alpha".encodeToByteArray(), "a.pdf") }

            landing.next shouldBe null
            rig.fs.readBytes("inbox/a.pdf") shouldBe newcomer
            rig.fs
                .listAllIndexable()
                .filter { !it.isDirectory }
                .map { it.relPath } shouldContainExactly listOf("inbox/a.pdf")
            TrashOps(rig.fs).copiesOf(id) shouldHaveSize 1
            dao.getByDocId(id) shouldBe before
        }

    /**
     * The same, but the sync tool carries another device's removal of the file at the return's path
     * before it is taken back: there is nothing to delete, and the document's row stays as it was,
     * in the trash, not live with its file gone.
     */
    @Test
    fun aReturnsCopyASyncToolRemovedBeforeItWasTakenBackLeavesTheRowAsItWas() =
        runTest {
            val id = trashed("a.pdf", "alpha")
            val before = dao.getByDocId(id)
            val landing = BeforeRemovalAt("inbox/a.pdf")
            val imports =
                importsOver(files = landing.over(rig.fs)) { _, relPath ->
                    landing.next = { rig.fs.delete(relPath) }
                    error("Metadata writes are disabled")
                }

            assertFailsWith<IllegalStateException> { imports.importBytes("alpha".encodeToByteArray(), "a.pdf") }

            landing.next shouldBe null
            rig.exists("inbox/a.pdf").shouldBeFalse()
            TrashOps(rig.fs).copiesOf(id) shouldHaveSize 1
            dao.getByDocId(id) shouldBe before
        }

    /**
     * A split taking back a part it imported, with the keep store on, cannot publish the part's
     * tombstone: the part stays in the library as it was, and the store keeps no copy of it. Such a
     * copy has no event behind it, so when the user then deletes the file outside the app, the
     * library shows the document missing while the store holds its bytes (simulation seed 20417).
     */
    @Test
    fun anImportWhoseTakeBackCannotBeRecordedKeepsNoCopy() =
        runTest {
            val keep = KeepStore(rig.fs, "test-installation")
            val imports =
                importsOver(keeps = true, recordTakenBack = { error("Metadata writes are disabled") }) { _, _ -> false }
            val imported =
                imports.importBytes("alpha".encodeToByteArray(), "a.pdf").shouldBeInstanceOf<ImportResult.Imported>()

            assertFailsWith<IllegalStateException> { imports.undoImport(imported) }

            rig.fs.sha256(imported.relPath) shouldBe imported.docId
            dao
                .getByDocId(imported.docId)
                .shouldNotBeNull()
                .isLive
                .shouldBeTrue()
            keep.entriesOf(imported.docId).shouldBeEmpty()
        }

    /** With the keep store on, an import taken back once its tombstone stands leaves a copy there. */
    @Test
    fun anImportTakenBackWithTheKeepStoreOnKeepsACopy() =
        runTest {
            val keep = KeepStore(rig.fs, "test-installation")
            val imports = importsOver(keeps = true) { _, _ -> false }
            val imported =
                imports.importBytes("alpha".encodeToByteArray(), "a.pdf").shouldBeInstanceOf<ImportResult.Imported>()

            imports.undoImport(imported)

            rig.exists(imported.relPath).shouldBeFalse()
            keep.entriesOf(imported.docId) shouldHaveSize 1
        }

    /** Whether to keep a copy is settled before the tombstone: a gate that shuts meanwhile changes nothing. */
    @Test
    fun anImportTakenBackAsTheKeepStoreShutsStillKeepsItsCopy() =
        runTest {
            val gate = KeepCapability(open = true)
            val imports = importsOver(gate = gate, recordTakenBack = { gate.update(open = false) }) { _, _ -> false }
            val imported =
                imports.importBytes("alpha".encodeToByteArray(), "a.pdf").shouldBeInstanceOf<ImportResult.Imported>()

            imports.undoImport(imported)

            KeepStore(rig.fs, "test-installation").entriesOf(imported.docId) shouldHaveSize 1
        }

    /**
     * An import service over this rig, seeing the library through [files], whose journal answers
     * [restoreReturned] as given, records a take-back through [recordTakenBack], and keeps what it
     * takes back in the keep store when it [keeps], which [gate] says.
     */
    private fun importsOver(
        files: LibraryFileSystem = rig.fs,
        keeps: Boolean = false,
        gate: KeepCapability = KeepCapability(keeps),
        recordTakenBack: suspend (docId: String) -> Unit = {},
        restoreReturned: suspend (docId: String, relPath: String) -> Boolean,
    ): ImportService {
        val takenBack = HashSet<String>()
        return ImportService(
            files,
            rig.db,
            rig.deviceDb.ocrQueueDao(),
            rig.clock,
            custody = DocumentCustody(files, "test-installation", gate, clock = rig.clock),
            serialize = { step ->
                step(
                    object : LockedJournal {
                        override suspend fun successorOf(docId: String): String = docId

                        override suspend fun isDeleted(docId: String): Boolean = docId in takenBack

                        override suspend fun isTrashed(docId: String): Boolean = false

                        override suspend fun isCurrent(docId: String): Boolean = true

                        override suspend fun restoreReturned(
                            docId: String,
                            relPath: String,
                        ): Boolean = restoreReturned(docId, relPath)

                        override suspend fun recordTakenBack(docId: String) {
                            recordTakenBack(docId)
                            takenBack += docId
                        }

                        override suspend fun trashTimes(): Map<String, Long?> = emptyMap()
                    },
                )
            },
        )
    }

    /** Trash the document of [content] at [relPath], its file into the trash, as this device does; returns its id. */
    private suspend fun trashed(
        relPath: String,
        content: String,
    ): String {
        rig.writePdf(relPath, content)
        rig.rescan()
        val id = rig.fs.sha256(relPath)
        rig.fs.move(relPath, TrashOps(rig.fs).trashTarget(relPath, id, rig.clock.nowMillis()))
        rig.clock.advance()
        rig.writer().commit(listOf(PendingOp.docTrash(id, relPath)))
        rig.rescan()
        return id
    }
}
