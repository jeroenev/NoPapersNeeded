package dev.npn.app.platform

import io.github.vinceglb.filekit.PlatformFile
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** An export may replace a file the user picked, so only a whole copy ever reaches it. */
class ExportPdfTest {
    private val picked =
        Files
            .createTempFile(
                "npn-export-test-",
                ".pdf",
            ).apply { writeText("a longer file from before") }

    @AfterTest
    fun cleanUp() {
        picked.deleteIfExists()
    }

    private suspend fun export(source: DocumentSource) = exportPdf(PlatformFile(picked.toFile()), source)

    @Test
    fun theCopyReplacesThePickedFile() =
        runTest {
            export { sink ->
                sink("the ".encodeToByteArray(), 4)
                sink("copy, and what a buffer held before".encodeToByteArray(), 4)
                true
            } shouldBe true

            picked.readText() shouldBe "the copy"
        }

    @Test
    fun aCopyThatFailsHalfWayLeavesThePickedFileAlone() =
        runTest {
            export { sink ->
                sink("part".encodeToByteArray(), 4)
                false
            } shouldBe false
            assertFailsWith<IOException> {
                export { sink ->
                    sink("part".encodeToByteArray(), 4)
                    throw IOException("disk full")
                }
            }

            picked.readText() shouldBe "a longer file from before"
        }
}
