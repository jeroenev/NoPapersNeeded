package dev.npn.core.xmp

import dev.npn.core.fs.BytesFile
import dev.npn.core.fs.collected
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDStream
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith

class PdfBoxXmpIOTest {
    private val io = PdfBoxXmpIO()

    /** A minimal valid one-page PDF. */
    private fun fixturePdf(): ByteArray {
        PDDocument().use { doc ->
            doc.addPage(PDPage())
            val out = ByteArrayOutputStream()
            doc.save(out)
            return out.toByteArray()
        }
    }

    @Test
    fun writeThenReadBackRoundtrips() =
        runTest {
            val data =
                xmp(
                    documentId = "d".repeat(64),
                    tags = listOf("invoice", "acme", "2026"),
                    title = "Baked Title",
                    correspondent = "ACME",
                    docType = "invoice",
                    docDate = "2026-07-15",
                    reviewed = "true",
                )
            val xmp = XmpSerializer.serialize(data)
            val baked = collected { io.writeBaked(BytesFile(fixturePdf()), xmp, data.tags, data.title, it) }

            io.readXmp(BytesFile(baked)) shouldBe xmp
        }

    @Test
    fun docInfoKeywordsAndTitleSet() =
        runTest {
            val tags = listOf("a", "b", "c")
            val xmp = XmpSerializer.serialize(xmp(tags = tags, title = "Doc T"))
            val baked = collected { io.writeBaked(BytesFile(fixturePdf()), xmp, tags, "Doc T", it) }

            org.apache.pdfbox.Loader.loadPDF(baked).use { doc ->
                doc.documentInformation.keywords shouldBe "a, b, c"
                doc.documentInformation.title shouldBe "Doc T"
            }
        }

    @Test
    fun writeBakedThrowsOnGarbage() =
        runTest {
            assertFailsWith<Throwable> {
                io.writeBaked(BytesFile("not a pdf".encodeToByteArray()), "<x/>", listOf("t"), null) { _, _ -> }
            }
        }

    /** A large PDF leaves in chunks, whatever the size of the streams in it: none is held whole. */
    @Test
    fun aBakedCopyIsHandedOverInChunks() =
        runTest {
            val chunk = 64 * 1024
            val stream = Random(1).nextBytes(40 * chunk)
            val pdf =
                PDDocument().use { doc ->
                    doc.addPage(PDPage().apply { setContents(PDStream(doc, stream.inputStream())) })
                    ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
                }
            val lengths = ArrayList<Int>()

            io.writeBaked(BytesFile(pdf), "<x/>", listOf("t"), null) { _, length -> lengths += length }

            (lengths.sum() > stream.size).shouldBeTrue()
            (lengths.max() <= chunk).shouldBeTrue()
        }

    @Test
    fun readXmpNullForPlainPdf() =
        runTest {
            io.readXmp(BytesFile(fixturePdf())) shouldBe null
        }

    @Test
    fun interopStringsPresentInMetadataStream() =
        runTest {
            val data = xmp(tags = listOf("interoptag"), documentId = "f".repeat(64))
            val xmp = XmpSerializer.serialize(data)
            val baked = collected { io.writeBaked(BytesFile(fixturePdf()), xmp, data.tags, null, it) }

            // Metadata streams are typically stored uncompressed. Check the raw bytes first; if the
            // strings are not literally present (compression), fall back to the exported XMP.
            val raw = baked.decodeToString()
            val rawHasSubject = raw.contains("dc:subject")
            val rawHasTag = raw.contains("interoptag")
            if (rawHasSubject && rawHasTag) {
                rawHasSubject.shouldBeTrue()
                rawHasTag.shouldBeTrue()
            } else {
                val exported = io.readXmp(BytesFile(baked))
                exported.shouldNotBeNull()
                exported.contains("dc:subject").shouldBeTrue()
                exported.contains("interoptag").shouldBeTrue()
            }
        }

    @Test
    fun exiftoolInteropIfAvailable() =
        runTest {
            val exiftool = onPathOrSkip("exiftool")
            val data = xmp(tags = listOf("exiftooltag"), title = "Exif Title")
            val xmp = XmpSerializer.serialize(data)
            val baked = collected { io.writeBaked(BytesFile(fixturePdf()), xmp, data.tags, data.title, it) }

            val tmp = java.io.File.createTempFile("npn-exif", ".pdf")
            try {
                tmp.writeBytes(baked)
                val proc =
                    ProcessBuilder(exiftool, "-Subject", "-Keywords", tmp.absolutePath)
                        .redirectErrorStream(true)
                        .start()
                val output = proc.inputStream.readBytes().decodeToString()
                proc.waitFor()
                output.contains("exiftooltag").shouldBeTrue()
            } finally {
                tmp.delete()
            }
        }

    /** [name]'s path on the PATH; the test is skipped, not passed, when it is not installed. */
    private fun onPathOrSkip(name: String): String {
        val found = findOnPath(name)
        assumeTrue("$name is not on the PATH", found != null)
        return checkNotNull(found)
    }

    private fun findOnPath(name: String): String? {
        val path = System.getenv("PATH") ?: return null
        for (dir in path.split(java.io.File.pathSeparator)) {
            val f = java.io.File(dir, name)
            if (f.canExecute()) return f.absolutePath
        }
        return null
    }
}
