package dev.npn.core.pdf

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDDocumentNameDictionary
import com.tom_roush.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import com.tom_roush.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import dev.npn.core.fs.BytesFile
import dev.npn.core.fs.ContentResolverExternalIo
import dev.npn.core.fs.JvmLibraryFileSystem
import dev.npn.core.fs.OpenFile
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.xmp.PdfBoxAndroidXmpIO
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** `PdfRenderer` and pdfbox-android over an open library file, on the device's real shared storage. */
class OpenFilePdfDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine get() = PdfBoxAndroidEngine(context)
    private lateinit var root: Path
    private lateinit var fs: JvmLibraryFileSystem

    @Before
    fun setup() {
        PdfBoxAndroidInit.ensure(context)
        root = Files.createTempDirectory(checkNotNull(context.getExternalFilesDir(null)).toPath(), "npn-pdf-test-")
        fs = JvmLibraryFileSystem(root, ContentResolverExternalIo(context))
    }

    @After
    fun teardown() {
        root.toFile().deleteRecursively()
    }

    /** One page per entry of [texts], with [xml] attached when given. */
    private fun pdf(
        vararg texts: String,
        xml: String? = null,
    ): ByteArray =
        PDDocument().use { doc ->
            for (text in texts) {
                val page = PDPage()
                doc.addPage(page)
                PDPageContentStream(doc, page).use { content ->
                    content.beginText()
                    content.setFont(PDType1Font.HELVETICA, FONT_SIZE)
                    content.newLineAtOffset(LEFT, TOP)
                    content.showText(text)
                    content.endText()
                }
            }
            if (xml != null) doc.attach(xml)
            ByteArrayOutputStream().also(doc::save).toByteArray()
        }

    private fun PDDocument.attach(xml: String) {
        val spec =
            PDComplexFileSpecification().apply {
                file = "invoice.xml"
                embeddedFile = PDEmbeddedFile(this@attach, ByteArrayInputStream(xml.encodeToByteArray()))
            }
        documentCatalog.names =
            PDDocumentNameDictionary(documentCatalog).apply {
                embeddedFiles = PDEmbeddedFilesNameTreeNode().apply { names = mapOf("invoice.xml" to spec) }
            }
    }

    /** Page [index] as drawn, checked to be a picture, by the hash of its PNG. */
    private fun PdfDocumentHandle.page(index: Int): String {
        val png = checkNotNull(renderPagePngOrNull(index, MAX_DIM))
        assertNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
        return sha256Bytes(png)
    }

    private fun onLibraryFile(
        bytes: ByteArray,
        block: suspend (OpenFile) -> Unit,
    ) = runBlocking {
        fs.writeBytesOnce("a.pdf", bytes)
        fs.openFile("a.pdf").use { block(it) }
    }

    @Test
    fun pagesAndTextComeFromTheOpenFile() =
        onLibraryFile(pdf("the first page", "the second page")) { file ->
            engine.open(file).use { handle ->
                // Drawn and read in turns: neither backend moves where the other reads.
                val first = handle.page(0)
                assertEquals("the second page", handle.extractText(1))
                assertTrue(handle.page(1) != first)
                assertEquals("the first page", handle.extractText(0))
                assertEquals(first, handle.page(0))
                assertEquals(2, handle.pageCount)
            }
            assertEquals("closing the PDF leaves the file open", fs.sha256("a.pdf"), file.sha256())
        }

    @Test
    fun anOpenDocumentOutlivesItsNameAndWhatTakesIt() =
        onLibraryFile(pdf("the first page", "the second page")) { file ->
            engine.open(file).use { handle ->
                val pages = listOf(handle.page(0), handle.page(1))
                fs.move("a.pdf", "b.pdf")
                assertEquals(pages, listOf(handle.page(0), handle.page(1)))
                fs.writeBytesOnce("a.pdf", pdf("another file"))
                assertEquals(pages, listOf(handle.page(0), handle.page(1)))
                fs.delete("b.pdf")
                assertEquals(pages, listOf(handle.page(0), handle.page(1)))
            }
        }

    /** Bytes that never were a file are staged for the renderer, and the staged copy does not stay. */
    @Test
    fun bytesInMemoryDrawAsTheFileDoes() {
        val bytes = pdf("the first page")
        var fromFile = ""
        onLibraryFile(bytes) { file -> engine.open(file).use { fromFile = it.page(0) } }

        runBlocking { engine.open(BytesFile(bytes)).use { assertEquals(fromFile, it.page(0)) } }

        val staged =
            context.cacheDir
                .list()
                .orEmpty()
                .filter { it.startsWith("npn-pdf-") }
        assertEquals(emptyList<String>(), staged)
    }

    @Test
    fun partsAttachmentsAndMetadataComeFromTheOpenFile() =
        onLibraryFile(pdf("the first page", "the second page", xml = "<invoice/>")) { file ->
            val xmpIO = PdfBoxAndroidXmpIO(context)

            val part = ByteArrayOutputStream()
            engine.extractPages(file, listOf(1)) { bytes, length -> part.write(bytes, 0, length) }
            engine.open(BytesFile(part.toByteArray())).use { handle ->
                assertEquals(1, handle.pageCount)
                assertEquals("the second page", handle.extractText(0))
            }
            assertNotNull(engine.firstEmbeddedXml(file) { it })
            assertEquals(null, xmpIO.readXmp(file))
            val copy = ByteArrayOutputStream()
            xmpIO.writeBaked(file, "<x/>", listOf("tax"), "A title") { bytes, length -> copy.write(bytes, 0, length) }
            val baked = BytesFile(copy.toByteArray())
            assertEquals("<x/>", xmpIO.readXmp(baked))
            engine.open(baked).use { assertEquals("the first page", it.extractText(0)) }
        }

    @Test
    fun aFileThatIsNoPdfIsRefused() =
        onLibraryFile("not a pdf".encodeToByteArray()) { file ->
            engine.open(file).use { handle ->
                assertThrows(PdfOpenException::class.java) { handle.renderPagePngOrNull(0, MAX_DIM) }
                assertThrows(PdfOpenException::class.java) { handle.extractText(0) }
            }
        }

    private companion object {
        const val MAX_DIM = 400
        const val FONT_SIZE = 24f
        const val LEFT = 50f
        const val TOP = 700f
    }
}
