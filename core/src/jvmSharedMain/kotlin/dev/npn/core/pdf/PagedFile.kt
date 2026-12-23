package dev.npn.core.pdf

import dev.npn.core.fs.OpenFile
import java.io.IOException

/**
 * An [OpenFile] read as the PDF parsers read one: byte by byte from a position they keep moving. It
 * reads a page of the file at a time and keeps the [PAGES] used last, so a parse costs few reads and
 * an open document little memory. The shared part of both PDFBox versions' `RandomAccessRead`, and
 * like those not for concurrent use.
 *
 * Closing the [file] is its opener's: the libraries close what they are given with the document.
 */
internal class PagedFile(
    private val file: OpenFile,
) {
    /** The size when opened; a file cut short since reads as ending early. */
    val length: Long = file.size

    var position: Long = 0
        private set

    val atEnd: Boolean get() = position >= length

    private class Page(
        val bytes: ByteArray,
        val filled: Int,
    )

    private val pages =
        object : LinkedHashMap<Long, Page>(PAGES, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Page>): Boolean = size > PAGES
        }

    /** The page [position] is in; its own field, as a parser reads thousands of bytes from each. */
    private var current: Page? = null
    private var currentIndex = -1L

    /** Move to [to], or to the end when it is past that; a negative one is a broken PDF's, and refused as one. */
    fun seek(to: Long) {
        if (to < 0) throw IOException("Invalid position $to")
        position = minOf(to, length)
    }

    fun read(): Int {
        val page = pageAtPosition() ?: return -1
        return page.bytes[(position++ % PAGE_SIZE).toInt()].toInt() and BYTE_MASK
    }

    /** The byte at [position], or -1 at the end, without moving on. */
    fun peek(): Int = read().also { if (it >= 0) position-- }

    fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        var done = 0
        while (done < length) {
            val page = pageAtPosition() ?: break
            val start = (position % PAGE_SIZE).toInt()
            val count = minOf(length - done, page.filled - start)
            page.bytes.copyInto(into, offset + done, start, start + count)
            position += count
            done += count
        }
        return if (done == 0) -1 else done
    }

    /** The page holding the byte at [position]; null when there is none. */
    private fun pageAtPosition(): Page? {
        if (atEnd) return null
        val index = position / PAGE_SIZE
        if (index != currentIndex) {
            current = pages.getOrPut(index) { load(index) }
            currentIndex = index
        }
        return current?.takeIf { position % PAGE_SIZE < it.filled }
    }

    private fun load(index: Long): Page {
        val bytes = ByteArray(PAGE_SIZE)
        val start = index * PAGE_SIZE
        var filled = 0
        while (filled < PAGE_SIZE) {
            val read = file.read(start + filled, bytes, filled, PAGE_SIZE - filled)
            if (read < 0) break
            filled += read
        }
        return Page(bytes, filled)
    }

    private companion object {
        const val PAGE_SIZE = 32 * 1024
        const val PAGES = 32
        const val LOAD_FACTOR = 0.75f
        const val BYTE_MASK = 0xFF
    }
}
