package dev.npn.core.pdf

import dev.npn.core.fs.OpenFile
import dev.npn.core.fs.asOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDNameTreeNode
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.InflaterInputStream
import javax.imageio.ImageIO

/**
 * Desktop [PdfEngine] using Apache PDFBox 3.x. Notable 3.x specifics vs pdfbox-android 2.x:
 * `Loader.loadPDF` (not `PDDocument.load`), which reads a page's streams only once it is drawn, and
 * `PDFRenderer.renderImage` returns a `BufferedImage`.
 */
internal class PdfBoxEngine(
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : PdfEngine {
    override suspend fun open(file: OpenFile): PdfDocumentHandle =
        withContext(io) { PdfBoxDocumentHandle(loadOrThrow(file)) }

    override suspend fun <T : Any> firstEmbeddedXml(
        file: OpenFile,
        read: (EmbeddedXmlFile) -> T?,
    ): T? =
        withContext(io) {
            loadOrThrow(file).use { doc ->
                val tree = doc.documentCatalog.names?.embeddedFiles ?: return@use null
                val candidates = mutableListOf<EmbeddedXmlCandidate>()
                val seen = mutableSetOf<org.apache.pdfbox.cos.COSDictionary>()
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

    private fun loadOrThrow(file: OpenFile): PDDocument =
        try {
            loadPdf(file)
        } catch (e: Exception) {
            throw PdfOpenException("Failed to load PDF", e)
        }

    override suspend fun imagesToPdf(images: List<ByteArray>): ByteArray =
        withContext(io) {
            PDDocument().use { doc ->
                for (imageBytes in images) {
                    val image: PDImageXObject =
                        when {
                            isJpeg(imageBytes) -> {
                                JPEGFactory.createFromByteArray(doc, imageBytes)
                            }

                            else -> {
                                val bufferedImage: BufferedImage =
                                    ImageIO.read(ByteArrayInputStream(imageBytes))
                                        ?: error("Unsupported image bytes (not decodable)")
                                LosslessFactory.createFromImage(doc, bufferedImage)
                            }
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
            loadOrThrow(file).use { src ->
                require(pageIndices.all { it in 0 until src.numberOfPages }) {
                    "page index out of range (pages: ${src.numberOfPages})"
                }
                PDDocument().use { dst ->
                    for (index in pageIndices) dst.importPage(src.getPage(index))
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

private class PdfBoxDocumentHandle(
    private val doc: PDDocument,
) : PdfDocumentHandle {
    override val pageCount: Int get() = doc.numberOfPages

    override val creationDate: Long? get() = doc.documentInformation.creationDate?.timeInMillis

    private val renderer: PDFRenderer by lazy { PDFRenderer(doc) }

    override fun extractText(pageIndex: Int): String {
        val stripper = PDFTextStripper()
        // PDFTextStripper page numbers are 1-based and inclusive.
        stripper.startPage = pageIndex + 1
        stripper.endPage = pageIndex + 1
        return stripper.getText(doc).trim()
    }

    override fun renderPagePng(
        pageIndex: Int,
        maxDimensionPx: Int,
    ): ByteArray {
        val page = doc.getPage(pageIndex)
        val box = page.cropBox
        val scale = pageRenderScale(box.width, box.height, maxDimensionPx)
        val image = renderer.renderImage(pageIndex, scale)
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        return out.toByteArray()
    }

    override fun close() {
        doc.close()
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
