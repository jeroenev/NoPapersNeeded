package dev.npn.core.pdf

import dev.npn.core.fs.OpenFile
import org.apache.pdfbox.Loader
import org.apache.pdfbox.io.RandomAccessRead
import org.apache.pdfbox.io.RandomAccessReadView
import org.apache.pdfbox.pdmodel.PDDocument

/**
 * Parse [file] with PDFBox, which reads the objects and streams of a page from it when that page is
 * drawn. [file] must stay open for as long as the document, and is still open once that is closed.
 */
internal fun loadPdf(file: OpenFile): PDDocument = Loader.loadPDF(PdfBoxFile(file))

/** An [OpenFile] as PDFBox 3's random access. */
private class PdfBoxFile(
    file: OpenFile,
) : RandomAccessRead {
    private val paged = PagedFile(file)
    private var closed = false

    override fun read(): Int = paged.read()

    override fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int = paged.read(into, offset, length)

    override fun getPosition(): Long = paged.position

    override fun seek(position: Long) = paged.seek(position)

    override fun length(): Long = paged.length

    override fun isEOF(): Boolean = paged.atEnd

    override fun createView(
        startPosition: Long,
        streamLength: Long,
    ): RandomAccessReadView = RandomAccessReadView(this, startPosition, streamLength)

    override fun isClosed(): Boolean = closed

    override fun close() {
        closed = true
    }
}
