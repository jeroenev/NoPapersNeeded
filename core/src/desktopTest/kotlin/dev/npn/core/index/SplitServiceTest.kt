package dev.npn.core.index

import dev.npn.core.db.DocumentEntity
import dev.npn.core.db.documentEntity
import dev.npn.core.db.isLive
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.OpenFile
import dev.npn.core.fs.libraryPdfs
import dev.npn.core.fs.withNameToken
import dev.npn.core.pdf.PdfBoxEngine
import dev.npn.core.pdf.PdfDocumentHandle
import dev.npn.core.pdf.PdfEngine
import dev.npn.core.pdf.PdfFixtures
import dev.npn.core.util.RecordingLog
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** A split is all or nothing: the parts of one that fails partway are taken back. */
class SplitServiceTest {
    private val rig = IndexRig.create()
    private val dao = rig.db.documentDao()

    @AfterTest
    fun tearDown() = rig.close()

    /** PDFBox, except that making the part numbered [failingPart] (1-based) throws [failure]. */
    private class FailingPart(
        private val failingPart: Int,
        private val failure: Throwable,
        private val real: PdfEngine = PdfBoxEngine(),
    ) : PdfEngine by real {
        private var made = 0

        override suspend fun extractPages(
            file: OpenFile,
            pageIndices: List<Int>,
            sink: (ByteArray, Int) -> Unit,
        ) {
            made++
            if (made == failingPart) throw failure
            real.extractPages(file, pageIndices, sink)
        }
    }

    private suspend fun stageOriginal(): DocumentEntity {
        val bytes = PdfFixtures.embeddedTextPdf("first page", "second page")
        rig.fs.writeBytesOnce("contract.pdf", bytes)
        val row =
            documentEntity(
                rig.fs.sha256("contract.pdf"),
                "contract.pdf",
                size = bytes.size.toLong(),
                mtime = 1,
            )
        dao.upsert(row)
        return row
    }

    /** Move [part]'s file and row to [target], as a storage-path rule settling its metadata does. */
    private suspend fun IndexRig.movePart(
        part: ImportResult.Imported,
        target: String,
    ) {
        moveFile(part.relPath, target)
        val meta = checkNotNull(fs.stat(target))
        db.documentDao().relocate(part.docId, target, meta.name, meta.size, meta.mtimeMillis)
    }

    @Test
    fun aFailedLaterPartTakesBackTheOnesAlreadyImported() =
        runTest {
            val original = stageOriginal()
            val badPage = IllegalStateException("bad page")
            val log = RecordingLog()
            val split = SplitService(rig.fs, FailingPart(2, badPage), rig.importService, dao, log)

            val result = split.split(original.docId, listOf(0..0, 1..1))

            result.shouldBeInstanceOf<SplitService.Result.Failed>().reason shouldBe SplitFailure.NOT_COMPLETED
            // The user is told only that the split did not complete; the log says which part broke, and how.
            val logged = log.entries.single()
            logged.message shouldStartWith "Making part 2 of "
            logged.error shouldBe badPage
            rig.fs.libraryPdfs() shouldBe listOf("contract.pdf")
            dao.getAllLive().map { it.docId } shouldBe listOf(original.docId)
            rig.deviceDb
                .ocrQueueDao()
                .observeQueue()
                .first()
                .shouldBeEmpty()
        }

    /** PDFBox, except that it runs [midPart] halfway through writing the part numbered [part] (1-based). */
    private class HalfWrittenPart(
        private val part: Int,
        private val real: PdfEngine = PdfBoxEngine(),
        private val midPart: suspend () -> Unit,
    ) : PdfEngine by real {
        private var made = 0

        override suspend fun extractPages(
            file: OpenFile,
            pageIndices: List<Int>,
            sink: (ByteArray, Int) -> Unit,
        ) {
            if (++made != part) return real.extractPages(file, pageIndices, sink)
            val whole = ByteArrayOutputStream()
            real.extractPages(file, pageIndices) { bytes, length -> whole.write(bytes, 0, length) }
            val bytes = whole.toByteArray()
            sink(bytes, bytes.size / 2)
            midPart()
            val rest = bytes.copyOfRange(bytes.size / 2, bytes.size)
            sink(rest, rest.size)
        }
    }

    /**
     * Parts reach the disk as they are made, so a split can end with half of one there: the disk
     * fills up, or the split is cancelled. Nothing of it stays, in the library or in its temp folder.
     */
    @Test
    fun aPartWrittenHalfwayLeavesNothing() =
        runTest {
            val original = stageOriginal()
            val pages = listOf(0..0, 1..1)
            for (part in 1..2) {
                val full = HalfWrittenPart(part) { throw IOException("disk full") }
                SplitService(rig.fs, full, rig.importService, dao)
                    .split(original.docId, pages)
                    .shouldBeInstanceOf<SplitService.Result.Failed>()
                    .reason shouldBe SplitFailure.NOT_COMPLETED
                shouldHoldOnlyTheOriginal(original)

                val cancelled = HalfWrittenPart(part) { throw CancellationException("closing") }
                assertFailsWith<CancellationException> {
                    SplitService(rig.fs, cancelled, rig.importService, dao).split(original.docId, pages)
                }
                shouldHoldOnlyTheOriginal(original)
            }
        }

    /** The part is complete and a PDF, but its pages can be another file's: it is dropped where it was staged. */
    @Test
    fun aFileWrittenOverWhileAPartIsWrittenIsNotSplit() =
        runTest {
            val original = stageOriginal()
            val overwritten = PdfFixtures.embeddedTextPdf("another file")
            val engine = HalfWrittenPart(2) { Files.write(rig.libRoot.resolve("contract.pdf"), overwritten) }

            val result = SplitService(rig.fs, engine, rig.importService, dao).split(original.docId, listOf(0..0, 1..1))

            result.shouldBeInstanceOf<SplitService.Result.Failed>().reason shouldBe SplitFailure.DOCUMENT_UNAVAILABLE
            shouldHoldOnlyTheOriginal(original)
            rig.fs.readBytes("contract.pdf") shouldBe overwritten
        }

    /** The library lists [original] alone, and no part is left staged. */
    private suspend fun shouldHoldOnlyTheOriginal(original: DocumentEntity) {
        rig.fs.libraryPdfs() shouldBe listOf(original.relPath)
        dao.getAllLive().map { it.docId } shouldBe listOf(original.docId)
        rig.fs.listAllUnder(NpnPaths.TMP_DIR).shouldBeEmpty()
    }

    /** The later parts would be another file's pages, under this document's name and metadata. */
    @Test
    fun aFileWrittenOverBetweenTwoPartsTakesBackTheFirst() =
        runTest {
            val original = stageOriginal()
            // One page, so the second part's is not even there.
            val overwritten = PdfFixtures.embeddedTextPdf("another file")
            val real = PdfBoxEngine()
            var made = 0
            val engine =
                object : PdfEngine by real {
                    override suspend fun extractPages(
                        file: OpenFile,
                        pageIndices: List<Int>,
                        sink: (ByteArray, Int) -> Unit,
                    ) {
                        if (++made == 2) Files.write(rig.libRoot.resolve("contract.pdf"), overwritten)
                        real.extractPages(file, pageIndices, sink)
                    }
                }

            val result = SplitService(rig.fs, engine, rig.importService, dao).split(original.docId, listOf(0..0, 1..1))

            result.shouldBeInstanceOf<SplitService.Result.Failed>().reason shouldBe SplitFailure.DOCUMENT_UNAVAILABLE
            rig.fs.libraryPdfs() shouldBe listOf("contract.pdf")
            rig.fs.readBytes("contract.pdf") shouldBe overwritten
        }

    /** The library's filesystem, counting in [open] the files opened over it and not closed again. */
    private class CountingOpenFiles(
        private val real: LibraryFileSystem,
    ) : LibraryFileSystem by real {
        var opened = 0
        var open = 0

        override suspend fun openFile(relPath: String): OpenFile {
            val file = real.openFile(relPath)
            opened++
            open++
            return object : OpenFile by file {
                override fun close() {
                    open--
                    file.close()
                }
            }
        }
    }

    /** An original left open could not be trashed after its split on Windows. */
    @Test
    fun aSplitClosesTheFileWhetherItCompletesOrNot() =
        runTest {
            val original = stageOriginal()
            val failing = FailingPart(2, IllegalStateException("bad page"))
            for (engine in listOf(failing, PdfBoxEngine())) {
                val fs = CountingOpenFiles(rig.fs)

                SplitService(fs, engine, rig.importService, dao).split(original.docId, listOf(0..0, 1..1))

                fs.opened shouldBe 1
                fs.open shouldBe 0
            }
        }

    @Test
    fun aSplitIntoOnePartIsRefused() =
        runTest {
            val original = stageOriginal()

            val result = splitService(rig.fs).split(original.docId, listOf(0..1))

            result.shouldBeInstanceOf<SplitService.Result.Failed>().reason shouldBe SplitFailure.INVALID_PARTS
            rig.fs.libraryPdfs() shouldBe listOf("contract.pdf")
        }

    /** The page count would be another file's, and so would the answer that the parts do not fit it. */
    @Test
    fun aFileWrittenOverWhileItsPagesAreCountedIsNotSplit() =
        runTest {
            val original = stageOriginal()
            val overwritten = PdfFixtures.embeddedTextPdf("another file")
            val real = PdfBoxEngine()
            val engine =
                object : PdfEngine by real {
                    override suspend fun open(file: OpenFile): PdfDocumentHandle {
                        Files.write(rig.libRoot.resolve("contract.pdf"), overwritten)
                        return real.open(file)
                    }
                }

            val result = SplitService(rig.fs, engine, rig.importService, dao).split(original.docId, listOf(0..0, 1..1))

            result.shouldBeInstanceOf<SplitService.Result.Failed>().reason shouldBe SplitFailure.DOCUMENT_UNAVAILABLE
            rig.fs.libraryPdfs() shouldBe listOf("contract.pdf")
        }

    /** Parts go through the import's placement, so a deleted document's old path does not swallow one. */
    @Test
    fun aPartLandingOnThePathOfADeletedDocumentIsIndexed() =
        runTest {
            val original = stageOriginal()
            // The deleted document's path is the one the first part is placed at, which its bytes name.
            val split =
                splitService(
                    object : LibraryFileSystem by rig.fs {
                        override suspend fun move(
                            fromRelPath: String,
                            toRelPath: String,
                        ) {
                            if ("(part 1, " in toRelPath) {
                                dao.upsert(documentEntity("d".repeat(64), toRelPath, deleted = true))
                            }
                            rig.fs.move(fromRelPath, toRelPath)
                        }
                    },
                )

            val result = split.split(original.docId, listOf(0..0, 1..1))

            val parts = result.shouldBeInstanceOf<SplitService.Result.Done>().parts.map { it as ImportResult.Imported }
            parts.map { it.relPath } shouldBe
                parts.mapIndexed { i, part -> withNameToken("contract.pdf", part.docId, label = "part ${i + 1}") }
            dao.getAllLive().map { it.docId } shouldContainExactlyInAnyOrder parts.map { it.docId } + original.docId
        }

    /**
     * A part that metadata moved after the split (a storage-path rule) is taken back from where it
     * is now; the file another import put at the name it left is not touched.
     */
    @Test
    fun aRollBackFollowsAMovedPartAndSparesTheFileAtItsOldName() =
        runTest {
            val original = stageOriginal()
            val split = SplitService(rig.fs, PdfBoxEngine(), rig.importService, dao)
            val result = split.split(original.docId, listOf(0..0, 1..1))
            val parts = result.shouldBeInstanceOf<SplitService.Result.Done>().parts
            val first = parts[0] as ImportResult.Imported
            rig.movePart(first, "acme/contract (part 1).pdf")
            rig.writePdf(first.relPath, "another document")

            split.rollBack(parts)

            rig.fs.libraryPdfs() shouldContainExactlyInAnyOrder listOf("contract.pdf", first.relPath)
            dao.getAllLive().map { it.docId } shouldBe listOf(original.docId)
        }

    /** Taking a part back never deletes bytes that are not the part's, wherever its row points. */
    @Test
    fun aRollBackKeepsAFileThatNoLongerHoldsThePart() =
        runTest {
            val original = stageOriginal()
            val split = SplitService(rig.fs, PdfBoxEngine(), rig.importService, dao)
            val result = split.split(original.docId, listOf(0..0, 1..1))
            val parts = result.shouldBeInstanceOf<SplitService.Result.Done>().parts
            val first = parts[0] as ImportResult.Imported
            rig.deleteFile(first.relPath)
            rig.writePdf(first.relPath, "replaced in place")

            split.rollBack(parts)

            rig.fs.libraryPdfs() shouldContainExactlyInAnyOrder listOf("contract.pdf", first.relPath)
            dao.getByDocId(first.docId) shouldBe null
        }

    /**
     * A part whose bytes were a document gone from the library brought that document back: it was
     * the user's before the split, so a split that fails later leaves it, as it leaves a duplicate.
     */
    @Test
    fun aRollBackLeavesADocumentAPartBroughtBack() =
        runTest {
            rig.writePdf("contract (part 1).pdf", "first page")
            rig.rescan()
            val doc = rig.fs.sha256("contract (part 1).pdf")
            rig.deleteFile("contract (part 1).pdf")
            rig.rescan()
            val part =
                rig.importService
                    .importBytes("first page".encodeToByteArray(), "contract (part 1).pdf", "")
                    .shouldBeInstanceOf<ImportResult.Imported>()
            part.broughtBack shouldBe true

            SplitService(rig.fs, PdfBoxEngine(), rig.importService, dao).rollBack(listOf(part))

            dao.getByDocId(doc)?.isLive shouldBe true
            rig.fs.sha256(part.relPath) shouldBe doc
        }

    @Test
    fun aCancelledSplitIsCancelledNotFailedAndTakesBackItsParts() =
        runTest {
            val original = stageOriginal()
            val engine = FailingPart(2, CancellationException("closing"))
            val split = SplitService(rig.fs, engine, rig.importService, dao)

            assertFailsWith<CancellationException> { split.split(original.docId, listOf(0..0, 1..1)) }

            rig.fs.libraryPdfs() shouldBe listOf("contract.pdf")
        }

    /**
     * A split over the rig's library whose filesystem cancels [job] right after it places a file
     * whose name ends with [partName]: the split's caller going away while that part is imported.
     */
    private fun cancellingOnPlacement(
        partName: String,
        job: () -> Job,
    ): SplitService {
        val fs =
            object : LibraryFileSystem by rig.fs {
                override suspend fun move(
                    fromRelPath: String,
                    toRelPath: String,
                ) {
                    rig.fs.move(fromRelPath, toRelPath)
                    if (partName in toRelPath) job().cancel()
                }
            }
        return splitService(fs)
    }

    /** A split over [fs], whose parts an import over it places. */
    private fun splitService(fs: LibraryFileSystem): SplitService =
        SplitService(fs, PdfBoxEngine(), rig.imports(fs), dao)

    /** A part placed while the split was cancelled is handed back to it, so its rollback takes that part too. */
    @Test
    fun aSplitCancelledWhileAPartIsPlacedTakesThatPartBack() =
        runTest {
            val original = stageOriginal()
            lateinit var job: Job
            val split = cancellingOnPlacement("(part 1, ") { job }

            job = launch { split.split(original.docId, listOf(0..0, 1..1)) }
            job.join()

            rig.fs.libraryPdfs() shouldBe listOf("contract.pdf")
            dao.getAllLive().map { it.docId } shouldBe listOf(original.docId)
            rig.deviceDb
                .ocrQueueDao()
                .observeQueue()
                .first()
                .shouldBeEmpty()
        }

    /** Cancelled while its last part is placed, the split still returns every part, for its caller to take back. */
    @Test
    fun aSplitCancelledWhileItsLastPartIsPlacedReturnsThatPart() =
        runTest {
            val original = stageOriginal()
            lateinit var job: Job
            val split = cancellingOnPlacement("(part 2, ") { job }
            var result: SplitService.Result? = null

            job = launch { result = split.split(original.docId, listOf(0..0, 1..1)) }
            job.join()

            val parts = result.shouldBeInstanceOf<SplitService.Result.Done>().parts
            parts shouldHaveSize 2
            split.rollBack(parts)
            rig.fs.libraryPdfs() shouldBe listOf("contract.pdf")
        }
}
