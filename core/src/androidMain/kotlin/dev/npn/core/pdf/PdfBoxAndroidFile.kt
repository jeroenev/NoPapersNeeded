package dev.npn.core.pdf

import android.content.Context
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.io.RandomAccessRead
import com.tom_roush.pdfbox.io.ScratchFile
import com.tom_roush.pdfbox.pdfparser.PDFParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import dev.npn.core.fs.OpenFile
import java.io.EOFException

/**
 * How much of a document pdfbox-android may hold in memory. Unlike PDFBox 3 it copies every stream of
 * a document while it parses it, so this, not the parser's source, decides what a large PDF costs;
 * the rest goes to a scratch file in the cache directory, which is deleted when the document closes.
 */
private const val PARSED_IN_MEMORY_BYTES = 16L * 1024 * 1024

/**
 * Parse [file] with pdfbox-android, setting the library up first. [file] is read during this call
 * only, as the parse copies what it needs; closing the document leaves it open.
 */
internal fun loadPdf(
    context: Context,
    file: OpenFile,
): PDDocument {
    PdfBoxAndroidInit.ensure(context)
    val scratch = ScratchFile(pdfMemory(context))
    var parsed = false
    try {
        val parser = PDFParser(PdfBoxAndroidFile(file), scratch)
        parser.parse()
        // The document owns the scratch file from here on, and closes it.
        return parser.pdDocument.also { parsed = true }
    } finally {
        if (!parsed) scratch.close()
    }
}

/** Where a document keeps its streams: in memory up to [PARSED_IN_MEMORY_BYTES], then in a scratch file. */
internal fun pdfMemory(context: Context): MemoryUsageSetting =
    MemoryUsageSetting.setupMixed(PARSED_IN_MEMORY_BYTES).setTempDir(context.cacheDir)

/** An [OpenFile] as pdfbox-android's (PDFBox 2's) random access. */
private class PdfBoxAndroidFile(
    file: OpenFile,
) : RandomAccessRead {
    private val paged = PagedFile(file)
    private var closed = false

    override fun read(): Int = paged.read()

    override fun read(into: ByteArray): Int = paged.read(into, 0, into.size)

    override fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int = paged.read(into, offset, length)

    override fun readFully(length: Int): ByteArray {
        val bytes = ByteArray(length)
        if (length > 0 && paged.read(bytes, 0, length) < length) throw EOFException()
        return bytes
    }

    override fun getPosition(): Long = paged.position

    override fun seek(position: Long) = paged.seek(position)

    override fun rewind(bytes: Int) = paged.seek(paged.position - bytes)

    override fun length(): Long = paged.length

    override fun isEOF(): Boolean = paged.atEnd

    override fun peek(): Int = paged.peek()

    override fun available(): Int = (paged.length - paged.position).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    override fun isClosed(): Boolean = closed

    override fun close() {
        closed = true
    }
}
