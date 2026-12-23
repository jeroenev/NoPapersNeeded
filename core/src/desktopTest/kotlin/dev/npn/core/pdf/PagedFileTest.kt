package dev.npn.core.pdf

import dev.npn.core.fs.BytesFile
import dev.npn.core.fs.OpenFile
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** [PagedFile] reads what the file holds, whatever page of it a read starts or ends in. */
class PagedFileTest {
    private val bytes = Random(1).nextBytes(SIZE)

    /** Seeks and reads all over a file larger than the pages kept, against the bytes themselves. */
    @Test
    fun readsEveryStretchAsItIs() {
        val file = PagedFile(BytesFile(bytes))
        val random = Random(2)
        repeat(2_000) {
            val at = random.nextInt(SIZE)
            val into = ByteArray(random.nextInt(1, 100_000))
            file.seek(at.toLong())
            val expected = minOf(into.size, SIZE - at)
            file.read(into, 0, into.size) shouldBe expected
            into.copyOf(expected).contentEquals(bytes.copyOfRange(at, at + expected)) shouldBe true
            file.position shouldBe at.toLong() + expected
        }
    }

    @Test
    fun readsByteByByteToTheEnd() {
        val file = PagedFile(BytesFile(bytes))
        val start = SIZE - 40_000
        file.seek(start.toLong())
        for (at in start until SIZE) {
            file.peek() shouldBe (bytes[at].toInt() and 0xFF)
            file.read() shouldBe (bytes[at].toInt() and 0xFF)
        }
        file.atEnd shouldBe true
        file.read() shouldBe -1
        file.peek() shouldBe -1
        file.read(ByteArray(1), 0, 1) shouldBe -1
    }

    @Test
    fun aSeekPastTheEndStopsThereAndANegativeOneFails() {
        val file = PagedFile(BytesFile(bytes))
        file.seek(Long.MAX_VALUE)
        file.position shouldBe SIZE.toLong()
        assertFailsWith<IOException> { file.seek(-1) }
    }

    /** [bytes], of which another program leaves the first [left] once the file is open. */
    private fun cutShort(
        bytes: ByteArray,
        left: Int,
    ) = object : OpenFile by BytesFile(bytes.copyOf(left)) {
        override val size: Long = bytes.size.toLong()
    }

    @Test
    fun readingWhatAFileCutShortNoLongerHasFails() {
        val file = PagedFile(cutShort(bytes, left = 50_000))
        file.read(ByteArray(20_000), 0, 20_000) shouldBe 20_000
        assertFailsWith<IOException> { file.read(ByteArray(100_000), 0, 100_000) }
        file.seek(60_000)
        assertFailsWith<IOException> { file.read() }
        assertFailsWith<IOException> { file.peek() }
    }

    /**
     * PDFBox looks for the header line by line until the file is at its end. It never got there in a
     * file emptied to be written over, and the parse, which nothing cancels, kept the session open.
     */
    @Test
    fun aParseOfAFileCutShortEnds() {
        val pdf = PdfFixtures.embeddedTextPdf("a page")
        for (left in listOf(0, 4, pdf.size / 2, pdf.size - 1)) {
            val parse = CompletableFuture.supplyAsync { runCatching { loadPdf(cutShort(pdf, left)).close() } }
            withClue("$left bytes left") { parse.get(20, TimeUnit.SECONDS).isFailure shouldBe true }
        }
    }

    private companion object {
        const val SIZE = 3_000_000
    }
}
