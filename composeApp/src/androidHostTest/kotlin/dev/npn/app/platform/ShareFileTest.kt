package dev.npn.app.platform

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * A shared copy is written into a directory of its own in the share directory, whatever name it was
 * handed, and copies older than a day are deleted on the next share.
 */
class ShareFileTest {
    private val cache: File = Files.createTempDirectory("npn-share").toFile()
    private val share = File(cache, "share").apply { mkdirs() }
    private val now = System.currentTimeMillis()

    @AfterTest
    fun cleanUp() {
        cache.deleteRecursively()
    }

    @Test
    fun aNameWithFoldersStaysInTheShareDirectory() {
        shareFile(share, "Invoices/October.pdf") shouldBe File(share, "Invoices_October.pdf")
        shareFile(share, "../cached.pdf").parentFile shouldBe share
        shareFile(share, "/abs.pdf").parentFile shouldBe share
    }

    @Test
    fun aPlainNameIsKept() {
        shareFile(share, "Invoice no. 12.pdf") shouldBe File(share, "Invoice no. 12.pdf")
    }

    @Test
    fun aNameThatNamesNoFileIsRefused() {
        assertFailsWith<IllegalArgumentException> { shareFile(share, "") }
    }

    /** What [writeShareCopy] makes of a document holding [bytes]. */
    private suspend fun shared(
        fileName: String,
        bytes: ByteArray,
    ): File =
        writeShareCopy(
            share,
            fileName,
            { sink ->
                sink(bytes, bytes.size)
                true
            },
            now,
        ).shouldNotBeNull()

    @Test
    fun twoSharesWithOneNameGetTwoFilesAndTheFirstKeepsItsBytes() =
        runTest {
            val first = shared("Invoice.pdf", "first".encodeToByteArray())
            val second = shared("Invoice.pdf", "second".encodeToByteArray())

            second shouldNotBe first
            first.name shouldBe "Invoice.pdf"
            second.name shouldBe "Invoice.pdf"
            first.parentFile?.parentFile shouldBe share
            second.parentFile?.parentFile shouldBe share
            first.readBytes().decodeToString() shouldBe "first"
            second.readBytes().decodeToString() shouldBe "second"
        }

    @Test
    fun aShareOlderThanADayIsDeletedAndARecentOneKept() =
        runTest {
            val old = shared("Old.pdf", byteArrayOf(1)).ageBy(2.days)
            val recent = shared("Recent.pdf", byteArrayOf(2)).ageBy(1.hours)
            val legacy = File(share, "Flat.pdf").apply { writeBytes(byteArrayOf(3)) }.ageBy(2.days)

            val next = shared("Next.pdf", byteArrayOf(4))

            old.exists() shouldBe false
            legacy.exists() shouldBe false
            recent.readBytes() shouldBe byteArrayOf(2)
            next.readBytes() shouldBe byteArrayOf(4)
        }

    /** A copy cut short is part of a document: nothing of it stays, whether the read or the write failed. */
    @Test
    fun aCopyThatCouldNotBeReadLeavesNothingBehind() =
        runTest {
            writeShareCopy(
                share,
                "Cut.pdf",
                { sink ->
                    sink(byteArrayOf(1), 1)
                    false
                },
                now,
            ) shouldBe null
            assertFailsWith<IOException> { writeShareCopy(share, "Full.pdf", { throw IOException("disk full") }, now) }

            share.list().orEmpty().toList() shouldBe emptyList()
        }

    /** Dates this share's copy (and the directory it was written to) [age] before [now]. */
    private fun File.ageBy(age: Duration): File =
        apply {
            setLastModified(now - age.inWholeMilliseconds)
            parentFile?.takeIf { it != share }?.setLastModified(now - age.inWholeMilliseconds)
        }
}
