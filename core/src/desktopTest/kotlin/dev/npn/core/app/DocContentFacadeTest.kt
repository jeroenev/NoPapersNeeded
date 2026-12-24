package dev.npn.core.app

import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.OpenFile
import dev.npn.core.ocr.FakeOcrEngine
import dev.npn.core.pdf.PdfFixtures
import dev.npn.core.pdf.isPng
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** What the content facade makes of a document's bytes, it makes of the document's own bytes only. */
class DocContentFacadeTest {
    /**
     * Printing streams the document's own bytes, as the file is read, and says when the file at its
     * path is another one written over it.
     */
    @Test
    fun aStreamedDocumentIsTheDocumentAndNeverAFileWrittenOverIt() =
        appSessionTest { rig ->
            val pdf = PdfFixtures.imageOnlyPdf(pages = 1)
            val id = rig.addPdf("doc.pdf", pdf)

            val streamed = ByteArrayOutputStream()
            rig.session.content.streamDocument(id) { bytes, length -> streamed.write(bytes, 0, length) } shouldBe true
            streamed.toByteArray() shouldBe pdf

            rig.writePdf("doc.pdf", PdfFixtures.imageOnlyPdf(pages = 2))
            rig.session.content.streamDocument(id) { _, _ -> } shouldBe false
            rig.session.content.streamDocument("no-such-document") { _, _ -> } shouldBe false
        }

    /** A copy that could not be written (a full disk) fails as that, not as a PDF that could not be baked. */
    @Test
    fun aBakedCopyThatCannotBeWrittenSaysWhy() =
        appSessionTest { rig ->
            val id = rig.addPdf("doc.pdf", PdfFixtures.imageOnlyPdf(pages = 1))

            assertFailsWith<IOException> {
                rig.session.content.streamBakedCopy(id) { _, _ -> throw IOException("disk full") }
            }.message shouldBe "disk full"
            rig.session.content.streamBakedCopy("no-such-document") { _, _ -> } shouldBe false
        }

    /**
     * Another file at the document's path, written over it since the last rescan, is not the
     * document: its page count is not recorded as the document's, nor a copy of it baked with the
     * document's metadata.
     *
     * The engine fails on every page, so the text extraction a scan queues leaves no sidecar (which
     * would record the document's own page count), and the number the file at the path would give is
     * never used. Draining that queue first keeps it from landing while this test runs.
     */
    @Test
    fun aFileWrittenOverTheDocumentIsNotReadAsIt() =
        appSessionTest(
            ocr = FakeOcrEngine(isAvailable = true, name = "failing").apply { failure = IllegalStateException("no") },
        ) { rig ->
            rig.writePdf("doc.pdf", PdfFixtures.imageOnlyPdf(pages = 2))
            rig.session.rescan()
            rig.session.work.drainOcr()
            val id = rig.docId("doc.pdf")
            rig.rowOf(id).pageCount.shouldBeNull()
            rig.writePdf("doc.pdf", PdfFixtures.imageOnlyPdf(pages = 3))

            val content = rig.session.content
            content.pageCount(id) shouldBe null
            content.streamDocument(id) { _, _ -> } shouldBe false
            content.streamBakedCopy(id) { _, _ -> } shouldBe false

            rig.rowOf(id).pageCount shouldBe null
        }

    /**
     * Pages are drawn from the document's file, never read into memory whole, and close with the
     * session; another file written over it shows none of its pages as the document's.
     */
    @Test
    fun pagesAreDrawnFromTheOpenFileOfTheDocumentOnly() {
        val files = CountedFiles()
        appSessionTest(files = files::over) { rig ->
            val pages = 3
            val id = rig.addPdf("doc.pdf", PdfFixtures.imageOnlyPdf(pages))
            rig.session.work.drainOcr()
            val content = rig.session.content
            files.wholeReads = 0

            repeat(pages) { isPng(content.renderPage(id, it, 200).shouldNotBeNull()) shouldBe true }
            content.renderPage(id, pages, 200) shouldBe null
            files.wholeReads shouldBe 0

            rig.writePdf("doc.pdf", PdfFixtures.imageOnlyPdf(pages = 5))
            content.renderPage(id, 0, 200) shouldBe null

            rig.writePdf("other.pdf", PdfFixtures.embeddedTextPdf("other"))
            rig.session.rescan()
            content.renderPage(rig.docId("other.pdf"), 0, 200).shouldNotBeNull()
            rig.session.close()
            files.open.get() shouldBe 0
            content.renderPage(id, 0, 200) shouldBe null
        }
    }

    /** The library's files, counting the ones held open and the PDFs read into memory whole. */
    private class CountedFiles {
        val open = AtomicInteger()

        @Volatile var wholeReads = 0

        fun over(fs: LibraryFileSystem): LibraryFileSystem =
            object : LibraryFileSystem by fs {
                override suspend fun readBytes(relPath: String): ByteArray {
                    if (relPath.endsWith(".pdf")) wholeReads++
                    return fs.readBytes(relPath)
                }

                override suspend fun openFile(relPath: String): OpenFile {
                    val file = fs.openFile(relPath)
                    open.incrementAndGet()
                    return object : OpenFile by file {
                        override fun close() {
                            open.decrementAndGet()
                            file.close()
                        }
                    }
                }
            }
    }
}
