package dev.npn.core.watch

import dev.npn.core.fs.TempDirTest
import dev.npn.core.fs.sha256Bytes
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import kotlin.test.Test

/**
 * A watched source goes only while it holds the bytes imported, and only once the library is proved
 * to hold them, asked after the source's own check; then the source is statted again, right before the
 * delete.
 */
class JvmWatchedFolderTest : TempDirTest("npn-watched-folder-test") {
    private val folder = JvmWatchedFolder(root)

    @Test
    fun theLibraryIsAskedOnlyForASourceStillHoldingItsBytes() =
        runTest {
            val imported = "the scan".encodeToByteArray()
            Files.write(root.resolve("scan.pdf"), imported)
            val listed = folder.listPdfs().single()
            var asked = 0

            // Written over since it was listed: its own check fails, and the library is never asked.
            val other = "the next scan, written over it".encodeToByteArray()
            Files.write(root.resolve("scan.pdf"), other)
            Files.setLastModifiedTime(root.resolve("scan.pdf"), FileTime.fromMillis(listed.mtimeMillis + 60_000))
            folder.delete(listed, sha256Bytes(imported)) { asked++ > -1 }.shouldBeFalse()
            asked shouldBe 0
            Files.exists(root.resolve("scan.pdf")).shouldBeTrue()

            // Its own bytes, but the library does not hold them (any more): it stays.
            val again = folder.listPdfs().single()
            folder.delete(again, sha256Bytes(other)) { asked++ < 0 }.shouldBeFalse()
            asked shouldBe 1
            Files.exists(root.resolve("scan.pdf")).shouldBeTrue()

            folder.delete(again, sha256Bytes(other)) { true }.shouldBeTrue()
            Files.exists(root.resolve("scan.pdf")).shouldBeFalse()
        }

    /**
     * A scanner that paused past the quiet window writes on while the library is asked: the import
     * holds only the start of the scan, and the source is the only whole copy (seed 52000584).
     */
    @Test
    fun aSourceWrittenOnWhileTheLibraryIsAskedStays() =
        runTest {
            val scan = root.resolve("scan.pdf")
            val start = "the first pages".encodeToByteArray()
            Files.write(scan, start)
            val listed = folder.listPdfs().single()

            folder
                .delete(listed, sha256Bytes(start)) {
                    Files.write(scan, ", and the rest".encodeToByteArray(), StandardOpenOption.APPEND)
                    true
                }.shouldBeFalse()
            Files.readString(scan) shouldBe "the first pages, and the rest"
        }

    /** The same for a listing with no mtime, whose source is proved by its hash before the library is asked. */
    @Test
    fun withNoMtimeASourceWrittenOnWhileTheLibraryIsAskedStays() =
        runTest {
            val scan = root.resolve("scan.pdf")
            val start = "the first pages".encodeToByteArray()
            Files.write(scan, start)
            val listed = folder.listPdfs().single().copy(mtimeMillis = 0)

            folder
                .delete(listed, sha256Bytes(start)) {
                    Files.write(scan, ", and the rest".encodeToByteArray(), StandardOpenOption.APPEND)
                    true
                }.shouldBeFalse()
            Files.readString(scan) shouldBe "the first pages, and the rest"
        }

    /** Gone while the library was asked, by another hand: nothing to delete, and no failure to log. */
    @Test
    fun aSourceGoneWhileTheLibraryIsAskedIsNotDeleted() =
        runTest {
            val scan = root.resolve("scan.pdf")
            val imported = "the scan".encodeToByteArray()
            Files.write(scan, imported)
            val listed = folder.listPdfs().single()

            folder
                .delete(listed, sha256Bytes(imported)) {
                    Files.delete(scan)
                    true
                }.shouldBeFalse()
        }
}
