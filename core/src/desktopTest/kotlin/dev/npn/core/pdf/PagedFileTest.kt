package dev.npn.core.pdf

import dev.npn.core.fs.BytesFile
import dev.npn.core.fs.OpenFile
import io.kotest.matchers.shouldBe
import java.io.IOException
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

    /** Another program cut the file short: it ends where it ends now, and nothing waits for more. */
    @Test
    fun aFileCutShortEndsEarly() {
        var held = bytes
        val cut =
            object : OpenFile by BytesFile(bytes) {
                override fun read(
                    position: Long,
                    into: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = BytesFile(held).read(position, into, offset, length)
            }
        val file = PagedFile(cut)
        held = bytes.copyOf(50_000)
        val into = ByteArray(100_000)
        file.read(into, 0, into.size) shouldBe 50_000
        file.read(into, 0, into.size) shouldBe -1
        file.read() shouldBe -1
    }

    private companion object {
        const val SIZE = 3_000_000
    }
}
