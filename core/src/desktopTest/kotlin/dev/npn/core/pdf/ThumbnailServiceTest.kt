package dev.npn.core.pdf

import dev.npn.core.db.DocumentDao
import dev.npn.core.db.DocumentEntity
import dev.npn.core.db.TempIndexDb
import dev.npn.core.db.documentEntity
import dev.npn.core.fs.TempDirTest
import dev.npn.core.index.requireByDocId
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test

class ThumbnailServiceTest : TempDirTest("npn-thumb-lib") {
    private val temp = TempIndexDb("npn-thumb-db")
    private val db = temp.db

    @AfterTest
    fun teardown() = temp.close()

    /** Writes a PDF reading [text] at `doc.pdf` and indexes it, returning its id. */
    private suspend fun indexedDoc(text: String): String {
        val bytes = PdfFixtures.embeddedTextPdf(text)
        fs.writeBytesOnce("doc.pdf", bytes)
        val docId = fs.sha256("doc.pdf")
        db.documentDao().upsert(documentEntity(docId, "doc.pdf", size = bytes.size.toLong(), mtime = 1))
        return docId
    }

    private fun service(
        store: ThumbnailStore,
        dao: DocumentDao = db.documentDao(),
    ) = ThumbnailService(PdfBoxEngine(), fs, store, dao, RenderGate(1))

    @Test
    fun generatesThumbnailAndBackfillsPageCount() =
        runTest {
            val docId = indexedDoc("hello world")
            val store = RecordingThumbnailStore()
            val service = service(store)

            val path = service.ensureThumbnail(docId, "doc.pdf")
            path shouldNotBe null
            store.writes[docId] shouldBe 1
            isPng(store.lastPng.shouldNotBeNull()).shouldBeTrue()

            // pageCount backfilled from the open handle.
            db.documentDao().requireByDocId(docId).pageCount shouldBe 2
            store.existing(docId) shouldBe path
        }

    /**
     * Thumbnails generate while the first rescan updates rows. The page-count backfill must touch
     * only that column: a row copy read before a fold moved the file must not move it back.
     */
    @Test
    fun backfillingThePageCountKeepsWhatAConcurrentFoldWrote() =
        runTest {
            val docId = indexedDoc("hello world")
            val dao = db.documentDao()
            // A fold moves the document just before the backfill writes, whichever way it writes.
            val racingDao =
                object : DocumentDao by dao {
                    suspend fun foldLands() {
                        val row = dao.getByDocId(docId).shouldNotBeNull()
                        dao.upsert(row.copy(relPath = "moved/doc.pdf", title = "Folded"))
                    }

                    override suspend fun upsert(doc: DocumentEntity) {
                        foldLands()
                        dao.upsert(doc)
                    }

                    override suspend fun fillPageCount(
                        docId: String,
                        pageCount: Int,
                    ) {
                        foldLands()
                        dao.fillPageCount(docId, pageCount)
                    }
                }
            val service = service(RecordingThumbnailStore(), racingDao)

            service.ensureThumbnail(docId, "doc.pdf") shouldNotBe null

            val row = dao.getByDocId(docId).shouldNotBeNull()
            row.pageCount shouldBe 2
            row.relPath shouldBe "moved/doc.pdf"
            row.title shouldBe "Folded"
        }

    @Test
    fun aKnownPageCountIsNeverOverwritten() =
        runTest {
            db.documentDao().upsert(
                documentEntity("d", "d.pdf", size = 1, mtime = 1, pageCount = 3),
            )
            db.documentDao().fillPageCount("d", 5)
            db
                .documentDao()
                .getByDocId("d")
                .shouldNotBeNull()
                .pageCount shouldBe 3
        }

    @Test
    fun secondCallHitsCacheAndDoesNotRegenerate() =
        runTest {
            val docId = indexedDoc("hi")
            val store = RecordingThumbnailStore()
            val service = service(store)

            val first = service.ensureThumbnail(docId, "doc.pdf")
            val second = service.ensureThumbnail(docId, "doc.pdf")
            second shouldBe first
            store.writes[docId] shouldBe 1 // only generated once
        }

    /** Android's cache directory may be cleared by the system behind the app's back. */
    @Test
    fun aThumbnailWhoseFileVanishedIsDrawnAgain() =
        runTest {
            val docId = indexedDoc("cleared")
            val dir = Files.createTempDirectory("npn-thumbs")
            val service = service(DirThumbnailStore(dir.toString()))

            val path = service.ensureThumbnail(docId, "doc.pdf").shouldNotBeNull()
            dir.toFile().deleteRecursively()

            service.ensureThumbnail(docId, "doc.pdf") shouldBe path
            isPng(Files.readAllBytes(Path.of(path))).shouldBeTrue()
            dir.toFile().deleteRecursively()
        }

    /**
     * Another file at the document's path (written over since the index looked) is not drawn for the
     * document: its thumbnail would be cached under the document's id for good, and its page count
     * recorded as the document's.
     */
    @Test
    fun aFileThatIsNotTheDocumentsGetsNoThumbnail() =
        runTest {
            val docId = indexedDoc("the document")
            fs.delete("doc.pdf")
            fs.writeBytesOnce("doc.pdf", PdfFixtures.embeddedTextPdf("another document"))
            val store = RecordingThumbnailStore()
            val service = service(store)

            service.ensureThumbnail(docId, "doc.pdf") shouldBe null

            store.writes.containsKey(docId).shouldBeFalse()
            db.documentDao().requireByDocId(docId).pageCount shouldBe null
        }

    @Test
    fun returnsNullWhenFileMissing() =
        runTest {
            val store = RecordingThumbnailStore()
            val service = service(store)
            service.ensureThumbnail("a".repeat(64), "nope.pdf") shouldBe null
        }

    @Test
    fun clearCacheDeletesEntriesAndForcesRegeneration() =
        runTest {
            val docId = indexedDoc("clear me")
            val store = RecordingThumbnailStore()
            val service = service(store)

            service.ensureThumbnail(docId, "doc.pdf")
            store.existing(docId) shouldNotBe null

            service.clearCache() shouldBe 1
            store.existing(docId) shouldBe null
            store.writes.containsKey(docId).shouldBeFalse() // file deleted via store

            // Next ensure regenerates (writes again).
            service.ensureThumbnail(docId, "doc.pdf")
            store.writes[docId] shouldBe 1
        }
}

private class RecordingThumbnailStore : ThumbnailStore {
    val writes = mutableMapOf<String, Int>()
    var lastPng: ByteArray? = null

    override suspend fun existing(docId: String): String? = pathOf(docId).takeIf { docId in writes }

    override suspend fun write(
        docId: String,
        png: ByteArray,
    ): String {
        writes[docId] = (writes[docId] ?: 0) + 1
        lastPng = png
        return pathOf(docId)
    }

    override suspend fun clear(): Int = writes.size.also { writes.clear() }

    private fun pathOf(docId: String) = "/cache/$docId.png"
}
