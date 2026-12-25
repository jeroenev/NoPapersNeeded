package dev.npn.core.pdf

import dev.npn.core.fs.OpenFile
import kotlin.math.sqrt

/**
 * An opened PDF document. Backed by a platform PDF library (PDFBox 3.x on desktop,
 * pdfbox-android + android.graphics.pdf.PdfRenderer on Android), none of which takes calls from two
 * threads at once: a caller that shares a handle makes its calls one after the other. Callers must
 * [close] the handle to release native/temp resources, and only then the file it was opened from.
 */
interface PdfDocumentHandle : AutoCloseable {
    val pageCount: Int

    /** The document-info `CreationDate`, in epoch millis; null when the PDF names none or a bad one. */
    val creationDate: Long?

    /** Embedded text layer for [pageIndex] (0-based); "" when the page has no text layer. */
    fun extractText(pageIndex: Int): String

    /**
     * Render [pageIndex] (0-based) to a PNG image (aspect preserved). The longer side is at most
     * [maxDimensionPx] pixels, but the shorter side is never starved of resolution on very
     * elongated pages (see [pageRenderScale]).
     */
    fun renderPagePng(
        pageIndex: Int,
        maxDimensionPx: Int,
    ): ByteArray

    /**
     * [renderPagePng], or null when the document has no page [pageIndex]. A platform that renders
     * with a separate backend answers the bounds from that backend, so drawing a page never needs
     * the parse a [pageCount] alone could cost.
     */
    fun renderPagePngOrNull(
        pageIndex: Int,
        maxDimensionPx: Int,
    ): ByteArray? = if (pageIndex in 0 until pageCount) renderPagePng(pageIndex, maxDimensionPx) else null
}

/**
 * The widest aspect ratio (longer:shorter) treated as "normal" when picking a render scale. Pages
 * more elongated than this — long store receipts, for instance — are scaled by their shorter
 * (readable) side instead of their longer side, so the text axis keeps enough pixels and does not
 * turn blurry when the viewer fits the page to screen. 3:1 covers letter/A4 comfortably.
 */
private const val MAX_NORMAL_ASPECT = 3f

/**
 * Upper bound on rendered pixels (width x height) so a fix for elongated pages can never blow up
 * memory: a very tall receipt at a high zoom bucket could otherwise render a huge bitmap. Sized to
 * comfortably hold the largest normal-page render (longest side ~4800px x its shorter side).
 */
private const val MAX_RENDER_PIXELS = 4800f * 2600f

/**
 * Scale factor (px per PDF point, user space is 72 DPI) to render a [widthPoints] x [heightPoints]
 * page at.
 *
 * For pages up to [MAX_NORMAL_ASPECT] the longer side is put at [maxDimensionPx]. For more
 * elongated pages the *shorter* side is instead put at `maxDimensionPx / MAX_NORMAL_ASPECT`, which
 * bumps the resolution along the readable axis (a tall receipt would otherwise get a very
 * low-resolution width and read blurry). Equivalent to capping the aspect ratio used for scaling.
 * The result is finally capped so total rendered pixels stay under [MAX_RENDER_PIXELS].
 */
fun pageRenderScale(
    widthPoints: Float,
    heightPoints: Float,
    maxDimensionPx: Int,
): Float {
    val longer = maxOf(widthPoints, heightPoints).coerceAtLeast(1f)
    val shorter = minOf(widthPoints, heightPoints).coerceAtLeast(1f)
    val byLonger = maxDimensionPx.toFloat() / longer
    val byShorter = (maxDimensionPx.toFloat() / MAX_NORMAL_ASPECT) / shorter
    // maxOf: for normal pages byLonger wins; for elongated pages byShorter is larger and lifts the
    // resolution so the shorter side is not starved.
    val scale = maxOf(byLonger, byShorter)
    // Cap total pixels; kotlin.math.sqrt keeps the aspect ratio while bounding the area.
    val pixelCap = sqrt(MAX_RENDER_PIXELS / (longer * shorter))
    return minOf(scale, pixelCap).coerceAtLeast(0.01f)
}

/**
 * Platform PDF engine. The interface allows the desktop PDFBox 3.x and Android
 * pdfbox-android/PdfRenderer implementations to differ.
 *
 * A PDF is given as an [OpenFile], which an implementation reads as it needs and never closes, so
 * what a large one costs in memory is the implementation's choice, not its caller's.
 */
interface PdfEngine {
    /**
     * Open [file] as a PDF; throws [PdfOpenException] on an invalid/corrupt file. A platform that
     * opens its backends lazily (Android) throws it from the first handle call that needs one. The
     * handle reads [file] for as long as it is open.
     */
    suspend fun open(file: OpenFile): PdfDocumentHandle

    /**
     * Hand the XML files embedded in [file] (PDF/A-3 attachments) to [read] one at a time, for
     * structured e-invoice detection, and return the first answer it gives; null when none did or
     * the document has none. A known e-invoice name goes first, then an attachment whose
     * `AFRelationship` marks it as the document's data, then the rest in document order.
     *
     * The attachments are untrusted, so each one is read only when its turn comes and is let go
     * before the next: at most [MAX_EMBEDDED_XML_FILES] of them, each at most
     * [MAX_EMBEDDED_XML_BYTES] and all together at most [MAX_EMBEDDED_XML_TOTAL_BYTES] once
     * decompressed. One that is not XML, is too large, or would exceed what is left is never handed
     * over.
     */
    suspend fun <T : Any> firstEmbeddedXml(
        file: OpenFile,
        read: (EmbeddedXmlFile) -> T?,
    ): T? = null

    /**
     * Combine JPEG/PNG page images into a single PDF (one image per page). The bytes depend only on
     * [images], so converting the same images again makes a duplicate, not another document.
     */
    suspend fun imagesToPdf(images: List<ByteArray>): ByteArray

    /**
     * Write a new PDF containing exactly the pages of [file] at [pageIndices] (0-based, in the
     * given order) to [sink] in chunks (the buffer and how much of it is filled): the pages of a
     * large PDF are too large to hold in memory whole. Throws [PdfOpenException] on an invalid source
     * and [IllegalArgumentException] on an empty or out-of-range index list; what [sink] throws is
     * rethrown. The source is never modified.
     */
    suspend fun extractPages(
        file: OpenFile,
        pageIndices: List<Int>,
        sink: (ByteArray, Int) -> Unit,
    )
}

class PdfOpenException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** One XML attachment a PDF carries (a PDF/A-3 embedded file), by its name and bytes. */
class EmbeddedXmlFile(
    val name: String,
    val bytes: ByteArray,
)

/**
 * Largest embedded XML attachment read for e-invoice detection. A structured invoice is kilobytes;
 * a larger file is not one, and reading it would only cost memory.
 */
const val MAX_EMBEDDED_XML_BYTES = 8 * 1024 * 1024

/**
 * Most embedded XML attachments read for e-invoice detection. An e-invoice PDF carries one; a few
 * more cover a PDF that also embeds other XML, while a PDF with dozens is not worth reading through.
 */
const val MAX_EMBEDDED_XML_FILES = 8

/** Most decompressed bytes read from all of a PDF's XML attachments together. */
const val MAX_EMBEDDED_XML_TOTAL_BYTES = 2 * MAX_EMBEDDED_XML_BYTES

/** JPEG magic bytes: FF D8 FF. */
internal fun isJpeg(bytes: ByteArray): Boolean =
    bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte()
