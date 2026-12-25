package dev.npn.core.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDNameTreeNode
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import com.tom_roush.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.npn.core.fs.DescriptorFile
import dev.npn.core.fs.OpenFile
import dev.npn.core.fs.STREAM_BUFFER_SIZE
import dev.npn.core.fs.asOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.InflaterInputStream

/**
 * Android [PdfEngine]. Text extraction and image->PDF use pdfbox-android (the PDFBox 2.x API, which
 * [loadPdf] opens a file with). Rendering uses the platform
 * `android.graphics.pdf.PdfRenderer` instead because pdfbox-android's renderer is unreliable.
 *
 * A handle opens each backend only when a call needs it ([LazyPdfDocumentHandle]): drawing a page
 * never parses the document with pdfbox-android, and counting pages or reading text never opens
 * `PdfRenderer`, which reads a library file through its own descriptor. pdfbox-android's resource
 * loader is set up once, through [PdfBoxAndroidInit].
 */
internal class PdfBoxAndroidEngine(
    private val context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : PdfEngine {
    override suspend fun open(file: OpenFile): PdfDocumentHandle =
        LazyPdfDocumentHandle(openText = { openText(file) }, openPages = { openPages(file) })

    override suspend fun <T : Any> firstEmbeddedXml(
        file: OpenFile,
        read: (EmbeddedXmlFile) -> T?,
    ): T? =
        withContext(io) {
            loadOrThrow(file).use { doc ->
                val tree = doc.documentCatalog.names?.embeddedFiles ?: return@use null
                val candidates = mutableListOf<EmbeddedXmlCandidate>()
                val seen = mutableSetOf<com.tom_roush.pdfbox.cos.COSDictionary>()
                var listed = 0

                fun visit(
                    node: PDNameTreeNode<PDComplexFileSpecification>,
                    depth: Int,
                ) {
                    if (depth > MAX_NAME_TREE_DEPTH || !seen.add(node.cosObject)) return
                    node.names.orEmpty().forEach { (key, spec) ->
                        if (++listed > MAX_EMBEDDED_FILE_ENTRIES) return
                        val name = spec.filename ?: key
                        if (name.lowercase().endsWith(".xml")) {
                            val relationship = spec.cosObject.getNameAsString(AF_RELATIONSHIP)
                            candidates +=
                                EmbeddedXmlCandidate(name, relationship) { budget ->
                                    (spec.embeddedFileUnicode ?: spec.embeddedFile)?.readSafeXml(budget)
                                }
                        }
                    }
                    node.kids.orEmpty().forEach { visit(it, depth + 1) }
                }
                visit(tree, 0)
                readFirstEmbeddedXml(candidates, read)
            }
        }

    private fun openText(file: OpenFile): PdfTextBackend = PdfBoxTextBackend(loadOrThrow(file))

    private fun loadOrThrow(file: OpenFile): PDDocument =
        try {
            loadPdf(context, file)
        } catch (e: Exception) {
            throw PdfOpenException("Failed to load PDF", e)
        }

    private fun openPages(file: OpenFile): PdfPageBackend {
        var pfd: ParcelFileDescriptor? = null
        try {
            // A copy of the descriptor, as the renderer closes the one it is given.
            pfd = if (file is DescriptorFile) ParcelFileDescriptor.dup(file.descriptor) else staged(file)
            return RendererPageBackend(PdfRenderer(pfd), pfd)
        } catch (e: Exception) {
            closeQuietly(pfd)
            throw PdfOpenException("Failed to open PDF for rendering", e)
        }
    }

    /**
     * [file], which has no descriptor of its own, copied to the cache directory, where `PdfRenderer`
     * can seek. The copy has no name once it is open, so it goes with its descriptor.
     */
    private fun staged(file: OpenFile): ParcelFileDescriptor {
        val copy = File.createTempFile("npn-pdf-", ".pdf", context.cacheDir)
        try {
            copy.outputStream().use { out ->
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                var position = 0L
                var read = file.read(position, buffer, 0, buffer.size)
                while (read >= 0) {
                    out.write(buffer, 0, read)
                    position += read
                    read = file.read(position, buffer, 0, buffer.size)
                }
            }
            return ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            copy.delete()
        }
    }

    override suspend fun imagesToPdf(images: List<ByteArray>): ByteArray =
        withContext(io) {
            PdfBoxAndroidInit.ensure(context)
            PDDocument().use { doc ->
                for (imageBytes in images) {
                    val image: PDImageXObject =
                        if (isJpeg(imageBytes)) {
                            JPEGFactory.createFromByteArray(doc, imageBytes)
                        } else {
                            val bitmap =
                                BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                                    ?: error("Unsupported image bytes (not decodable)")
                            LosslessFactory.createFromImage(doc, bitmap)
                        }
                    val page = PDPage(PDRectangle(image.width.toFloat(), image.height.toFloat()))
                    doc.addPage(page)
                    PDPageContentStream(doc, page).use { cs ->
                        cs.drawImage(image, 0f, 0f, image.width.toFloat(), image.height.toFloat())
                    }
                }
                doc.identifyBy(images)
                val out = ByteArrayOutputStream()
                doc.save(out)
                out.toByteArray()
            }
        }

    override suspend fun extractPages(
        file: OpenFile,
        pageIndices: List<Int>,
        sink: (ByteArray, Int) -> Unit,
    ): Unit =
        withContext(io) {
            require(pageIndices.isNotEmpty()) { "pageIndices must not be empty" }
            loadOrThrow(file).use { source ->
                require(pageIndices.all { it in 0 until source.numberOfPages }) {
                    "page index out of range (pages: ${source.numberOfPages})"
                }
                // Importing a page copies its content stream into the new document.
                PDDocument(pdfMemory(context)).use { dst ->
                    for (index in pageIndices) dst.importPage(source.getPage(index))
                    sink.asOutputStream().use { dst.save(it) }
                }
            }
        }
}

/** Gives the document the `/ID` of [images] ([imagesPdfId]) rather than one PDFBox seeds from the clock. */
private fun PDDocument.identifyBy(images: List<ByteArray>) {
    val id = COSString(imagesPdfId(images))
    val ids =
        COSArray().apply {
            add(id)
            add(id)
        }
    document.trailer.setItem(COSName.ID, ids)
}

private class PdfBoxTextBackend(
    private val document: PDDocument,
) : PdfTextBackend {
    override val pageCount: Int get() = document.numberOfPages

    override val creationDate: Long? get() = document.documentInformation.creationDate?.timeInMillis

    override fun extractText(pageIndex: Int): String {
        val stripper = PDFTextStripper()
        stripper.startPage = pageIndex + 1
        stripper.endPage = pageIndex + 1
        return stripper.getText(document).trim()
    }

    override fun close() {
        try {
            document.close()
        } catch (_: Exception) {
        }
    }
}

private class RendererPageBackend(
    private val renderer: PdfRenderer,
    private val pfd: ParcelFileDescriptor,
) : PdfPageBackend {
    override val pageCount: Int get() = renderer.pageCount

    override fun renderPagePng(
        pageIndex: Int,
        maxDimensionPx: Int,
    ): ByteArray {
        val page = renderer.openPage(pageIndex)
        try {
            val srcW = page.width.coerceAtLeast(1)
            val srcH = page.height.coerceAtLeast(1)
            val scale = pageRenderScale(srcW.toFloat(), srcH.toFloat(), maxDimensionPx)
            val outW = (srcW * scale).toInt().coerceAtLeast(1)
            val outH = (srcH * scale).toInt().coerceAtLeast(1)
            val bitmap = createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            // White background: PDF pages are drawn on transparent by default.
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            return out.toByteArray()
        } finally {
            page.close()
        }
    }

    override fun close() {
        try {
            renderer.close()
        } catch (_: Exception) {
        }
        closeQuietly(pfd)
    }
}

private fun closeQuietly(pfd: ParcelFileDescriptor?) {
    try {
        pfd?.close()
    } catch (_: Exception) {
    }
}

private const val MAX_NAME_TREE_DEPTH = 32

/** The PDF/A-3 file specification key naming how an attachment relates to the document. */
private const val AF_RELATIONSHIP = "AFRelationship"

/** Decode only unfiltered or Flate streams, incrementally, without PDFBox's eager filter buffers. */
private fun PDEmbeddedFile.readSafeXml(budget: EmbeddedXmlBudget): ByteArray? {
    val stream = cosObject
    if (stream.getDictionaryObject(COSName.DECODE_PARMS) != null) return null
    val filters = stream.filters
    val filter = if (filters is COSArray && filters.size() == 1) filters.getObject(0) else filters
    if (filter != null && filter != COSName.FLATE_DECODE && filter != COSName.FL) return null
    return stream.createRawInputStream().use { raw ->
        if (filter == null) {
            budget.read(raw)
        } else {
            InflaterInputStream(raw).use { budget.read(it) }
        }
    }
}
