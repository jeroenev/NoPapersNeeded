package dev.npn.core.app

import dev.npn.core.db.DocumentEntity
import dev.npn.core.db.documentEntity
import dev.npn.core.fs.OpenFile
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.pdf.PdfDocumentHandle
import dev.npn.core.pdf.PdfEngine
import dev.npn.core.pdf.RenderGate
import dev.npn.core.sim.InMemoryLibraryFileSystem
import dev.npn.core.sim.SimPdf
import dev.npn.core.sim.SimPdfEngine
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How long a viewed document stays open, and whose pages it shows, while its file is moved,
 * replaced and written over. The simulated page names the hash of the bytes it was drawn from.
 */
class ViewedDocumentsTest {
    /** The simulated engine, counting the documents it opens, with a [drawing] hook before each page. */
    private class Engine(
        private val engine: PdfEngine = SimPdfEngine(),
    ) : PdfEngine by engine {
        var opened = 0
        var closed = 0
        var drawing: () -> Unit = {}
        var opening: suspend () -> Unit = {}

        override suspend fun open(file: OpenFile): PdfDocumentHandle {
            opening()
            val handle = engine.open(file)
            opened++
            return object : PdfDocumentHandle by handle {
                override fun renderPagePngOrNull(
                    pageIndex: Int,
                    maxDimensionPx: Int,
                ): ByteArray? {
                    drawing()
                    return handle.renderPagePngOrNull(pageIndex, maxDimensionPx)
                }

                override fun close() {
                    closed++
                    handle.close()
                }
            }
        }
    }

    private class Rig(
        test: TestScope,
        keepOpen: Duration,
    ) {
        val fs = InMemoryLibraryFileSystem(now = { NOW + test.testScheduler.currentTime })
        val engine = Engine()
        var staleFiles = 0
        val viewed =
            ViewedDocuments(
                test.backgroundScope,
                fs,
                engine,
                RenderGate(2, StandardTestDispatcher(test.testScheduler)),
                keepOpen,
                onStaleFile = { staleFiles++ },
            )

        /** Put a PDF of three pages named [label] at [relPath] and return its row. */
        fun add(
            relPath: String,
            label: String = relPath,
        ): DocumentEntity {
            val bytes = SimPdf.bytes(label, pages = 3)
            fs.externalWriteAtomic(relPath, bytes)
            return rowAt(relPath, sha256Bytes(bytes))
        }

        fun rowAt(
            relPath: String,
            docId: String,
        ): DocumentEntity {
            val stat = checkNotNull(fs.statAt(relPath))
            return documentEntity(docId, relPath = relPath).copy(size = stat.size, mtime = stat.mtimeMillis)
        }

        /** Draw page [page] of [row] and check it is a page of that document. */
        suspend fun turnTo(
            row: DocumentEntity,
            page: Int = 0,
        ) {
            val png = viewed.renderPage(row, page, MAX_DIM).shouldNotBeNull()
            png.decodeToString() shouldBe "png:${row.docId}:$page"
        }
    }

    private fun viewing(
        keepOpen: Duration = 30.seconds,
        block: suspend TestScope.(Rig) -> Unit,
    ) = runTest {
        val rig = Rig(this, keepOpen)
        block(rig)
        rig.viewed.close()
        rig.fs.openFiles.size shouldBe 0
        rig.engine.closed shouldBe rig.engine.opened
    }

    @Test
    fun turningPagesOpensTheDocumentOnce() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            repeat(3) { rig.turnTo(row, it) }
            rig.viewed.renderPage(row, 3, MAX_DIM) shouldBe null
            rig.engine.opened shouldBe 1
        }

    @Test
    fun aDocumentClosesOnceNoPageWasTurnedForAWhile() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            rig.turnTo(row)
            delay(29.seconds)
            rig.turnTo(row, 1)
            delay(29.seconds)
            rig.fs.openFiles.size shouldBe 1
            delay(2.seconds)
            rig.fs.openFiles.size shouldBe 0
            rig.turnTo(row, 2)
            rig.engine.opened shouldBe 2
        }

    @Test
    fun onlyTheDocumentsViewedLastStayOpen() =
        viewing { rig ->
            val rows = listOf("a", "b", "c").map { rig.add("$it.pdf") }
            rows.forEach { rig.turnTo(it) }
            rig.turnTo(rows[0], 1)
            rig.turnTo(rig.add("d.pdf"))
            rig.fs.openFiles.size shouldBe 3
            rig.engine.opened shouldBe 4
            rig.turnTo(rows[0], 2)
            rig.engine.opened shouldBe 4
            // The one viewed longest ago went.
            rig.turnTo(rows[1], 1)
            rig.engine.opened shouldBe 5
        }

    @Test
    fun withNothingKeptOpenADocumentIsOpenOnlyWhileAPageOfItIsWanted() =
        viewing(keepOpen = Duration.ZERO) { rig ->
            val row = rig.add("a.pdf")
            List(3) { page -> async { rig.turnTo(row, page) } }.awaitAll()
            rig.fs.openFiles.size shouldBe 0
            rig.engine.opened shouldBe 1
        }

    @Test
    fun aMovedDocumentIsOpenedAgainFromItsNewPath() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            rig.turnTo(row)
            rig.fs.move("a.pdf", "filed/a.pdf")
            rig.turnTo(rig.rowAt("filed/a.pdf", row.docId), 1)
            rig.engine.opened shouldBe 2
            rig.fs.openFiles.size shouldBe 1
        }

    /** Trashed or deleted, there is no page to show, and the file is let go. */
    @Test
    fun aDocumentWhoseFileIsGoneIsClosed() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            rig.turnTo(row)
            rig.fs.delete("a.pdf")
            rig.viewed.renderPage(row, 1, MAX_DIM) shouldBe null
            rig.fs.openFiles.size shouldBe 0
        }

    /** A bake or a sync tool puts another file at the path, or a program writes over the one there. */
    @Test
    fun anotherFileAtTheDocumentsPathIsNeverShownAsIt() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            val own = checkNotNull(rig.fs.bytesAt("a.pdf")).copyOf()
            val other = SimPdf.bytes("other", pages = 3, size = own.size)
            other.size shouldBe own.size

            for (replace in listOf(
                rig.fs::externalOverwriteInPlace,
                { path, to -> rig.fs.externalWriteAtomic(path, to) },
            )) {
                rig.turnTo(row)
                delay(1.seconds)
                replace("a.pdf", other)
                rig.viewed.renderPage(row, 1, MAX_DIM) shouldBe null
                rig.fs.openFiles.size shouldBe 0
                // The document's own bytes again, under a stat its row does not know: proven by their hash.
                rig.fs.externalWriteAtomic("a.pdf", own)
            }
            rig.turnTo(row, 2)
            rig.staleFiles shouldBe 2
        }

    @Test
    fun aPageDrawnWhileTheFileIsWrittenOverIsNotShown() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            rig.turnTo(row)
            rig.engine.drawing = { rig.fs.externalOverwriteInPlace("a.pdf", SimPdf.bytes("other", pages = 3)) }
            rig.viewed.renderPage(row, 1, MAX_DIM) shouldBe null
            rig.staleFiles shouldBe 1
        }

    /** A move changes no byte: the page being drawn is the document's still. */
    @Test
    fun aPageDrawnWhileTheFileIsMovedIsShown() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            rig.turnTo(row)
            rig.engine.drawing = { rig.fs.externalMove("a.pdf", "b.pdf") }
            rig.turnTo(row, 1)
            rig.staleFiles shouldBe 0
            rig.fs.openFiles.size shouldBe 0
        }

    @Test
    fun aFailedPageIsDrawnFromTheDocumentOpenedAfresh() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            rig.engine.drawing = { error("broken page") }
            assertFailsWith<IllegalStateException> { rig.viewed.renderPage(row, 0, MAX_DIM) }
            rig.fs.openFiles.size shouldBe 0
            rig.engine.drawing = {}
            rig.turnTo(row)
        }

    /** A page turned past before it was drawn is given up, and leaves the document open for the next. */
    @Test
    fun aPageGivenUpLeavesTheDocumentOpen() =
        viewing { rig ->
            val row = rig.add("a.pdf")
            rig.turnTo(row)
            val first = launch { rig.viewed.renderPage(row, 1, MAX_DIM) }
            val waiting = launch { rig.viewed.renderPage(row, 2, MAX_DIM) }
            runCurrent()
            waiting.cancelAndJoin()
            first.cancelAndJoin()
            rig.turnTo(row, 2)
            rig.engine.opened shouldBe 1
        }

    /** Opening parses the document on the desktop, so it is as bounded as drawing: two at once here. */
    @Test
    fun noMoreDocumentsAreOpenedAtOnceThanTheGateLetsDraw() =
        viewing { rig ->
            var opening = 0
            var most = 0
            rig.engine.opening = {
                most = maxOf(most, ++opening)
                delay(1.seconds)
                opening--
            }
            listOf("a.pdf", "b.pdf", "c.pdf").map { rig.add(it) }.map { launch { rig.turnTo(it) } }.joinAll()
            most shouldBe 2
        }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val MAX_DIM = 1200
    }
}
