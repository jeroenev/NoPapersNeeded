package dev.npn.core.fs

import dev.npn.core.sim.InMemoryLibraryFileSystem
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** What is made of a document's file counts only when the file held the document's bytes throughout. */
class DocumentFileTest {
    private val own = "the document".encodeToByteArray()
    private val other = "another file".encodeToByteArray()
    private val docId = sha256Bytes(own)

    /** Run [block] over a folder holding the document at `a.pdf`; no file may be left open after it. */
    private fun fileTest(block: suspend TestScope.(InMemoryLibraryFileSystem) -> Unit) =
        runTest {
            val fs = InMemoryLibraryFileSystem(now = { NOW + testScheduler.currentTime })
            fs.externalWriteAtomic("a.pdf", own)
            block(fs)
            fs.openFiles.size shouldBe 0
        }

    private fun DocumentFile.text(): String {
        val bytes = ByteArray(file.size.toInt())
        file.read(0, bytes, 0, bytes.size)
        return bytes.decodeToString()
    }

    @Test
    fun theDocumentsOwnFileIsReadFromTheOpenFile() =
        fileTest { fs -> fs.withDocument("a.pdf", docId) { it.text() } shouldBe "the document" }

    @Test
    fun aFileOfOtherBytesIsNotOpenedAsTheDocument() =
        fileTest { fs ->
            fs.externalWriteAtomic("a.pdf", other)

            fs.withDocument("a.pdf", docId) { error("read as the document") } shouldBe null
        }

    @Test
    fun aMissingFileThrowsRatherThanCountAsAnotherFile() =
        fileTest { fs -> assertFailsWith<IOException> { fs.withDocument("gone.pdf", docId) { it.text() } } }

    @Test
    fun aFileWrittenOverWhileItIsReadGivesNothing() =
        fileTest { fs ->
            fs.withDocument("a.pdf", docId) {
                fs.externalOverwriteInPlace("a.pdf", other)
                it.text()
            } shouldBe null
        }

    /** The failure is the other bytes', not the document's. */
    @Test
    fun aFailureOverAFileWrittenOverIsNotTheDocuments() =
        fileTest { fs ->
            fs.withDocument<String>("a.pdf", docId) {
                fs.externalOverwriteInPlace("a.pdf", other)
                error("not a PDF")
            } shouldBe null
        }

    @Test
    fun aFailureOverTheDocumentsOwnBytesIsRethrown() =
        fileTest { fs ->
            assertFailsWith<IllegalStateException> { fs.withDocument<String>("a.pdf", docId) { error("not a PDF") } }
        }

    /** The open file reads on wherever its name went, or whatever took it. */
    @Test
    fun aFileMovedReplacedOrDeletedWhileItIsReadIsStillTheDocument() =
        fileTest { fs ->
            val changes =
                listOf<(InMemoryLibraryFileSystem) -> Unit>(
                    { it.externalMove("a.pdf", "b.pdf") },
                    { it.externalWriteAtomic("a.pdf", other) },
                    { it.externalDelete("a.pdf") },
                )
            for (change in changes) {
                fs.externalWriteAtomic("a.pdf", own)
                fs.withDocument("a.pdf", docId) {
                    change(fs)
                    it.text()
                } shouldBe "the document"
            }
        }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
