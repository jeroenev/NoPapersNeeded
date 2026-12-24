package dev.npn.core.fs

import io.kotest.matchers.shouldBe
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.test.Test

class StreamTailTest {
    private val bytes = "0123456789".encodeToByteArray()

    /** A content provider's pipe: it cannot seek, so a skip does nothing. */
    private class Pipe(
        private val source: InputStream,
    ) : InputStream() {
        override fun read(): Int = source.read()

        override fun skip(count: Long): Long = 0
    }

    private fun tail(
        size: Long,
        maxBytes: Int,
    ): List<String> =
        listOf(ByteArrayInputStream(bytes), Pipe(ByteArrayInputStream(bytes)))
            .map { it.readTail(size, maxBytes).decodeToString() }

    @Test
    fun readsTheEndWhetherOrNotTheStreamSeeks() {
        tail(size = 10, maxBytes = 3) shouldBe listOf("789", "789")
        tail(size = 10, maxBytes = 100) shouldBe listOf("0123456789", "0123456789")
    }

    /** Cut short since it was listed: it has no end to show. */
    @Test
    fun aFileShorterThanItWasListedHasNoTail() {
        tail(size = 50, maxBytes = 3) shouldBe listOf("", "")
    }
}
