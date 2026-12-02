package dev.npn.core.app

import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.libraryPdfs
import dev.npn.core.model.FieldKeys
import dev.npn.core.pdf.PdfFixtures
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.io.IOException
import kotlin.test.Test

/**
 * A bake whose copy of its original into the keep store fails leaves the original under its
 * recovery name with its intent open (#116): the rescans' recovery keeps it, then deletes it, and
 * until then no rescan takes it as a superseded original.
 */
class BakeKeepRetryTest {
    private val refusals = KeepRefusals()

    /** A copy into the store that throws leaves the original to the next rescan, which keeps it. */
    @Test
    fun anOriginalWhoseCopyFailedIsKeptByTheNextRescan() =
        appSessionTest(files = refusals::over) { rig ->
            val original = baked(rig) { refusals.throwing = 1 }

            rig.fs
                .libraryPdfs()
                .filter(NpnPaths.Temp::isRecovery)
                .size shouldBe 1
            keptOf(rig).shouldBeEmpty()

            rig.session.rescan()

            keptOf(rig) shouldContainExactly listOf(original)
            rig.fs.libraryPdfs() shouldContainExactly listOf("a.pdf")
        }

    /**
     * A copy the store does not take (it does not verify) leaves the original aside, and so does a
     * recovery whose copy fails the same way: the rescan after it leaves the file be, and a later
     * one keeps it.
     */
    @Test
    fun anOriginalTheStoreDidNotTakeWaitsForARecoveryThatKeepsIt() =
        appSessionTest(files = refusals::over) { rig ->
            val original = baked(rig) { refusals.unverified = 2 }

            rig.session.rescan()

            rig.fs
                .libraryPdfs()
                .filter(NpnPaths.Temp::isRecovery)
                .size shouldBe 1
            keptOf(rig).shouldBeEmpty()

            rig.session.rescan()

            keptOf(rig) shouldContainExactly listOf(original)
            rig.fs.libraryPdfs() shouldContainExactly listOf("a.pdf")
        }

    /** Bake a document at `a.pdf` with the keep store on, [refuse] armed first; returns the original's id. */
    private suspend fun baked(
        rig: AppSessionRig,
        refuse: () -> Unit,
    ): String {
        rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
        rig.session.rescan()
        val original = rig.docId("a.pdf")
        rig.session.meta.applyEdits(listOf(original), fields = mapOf(FieldKeys.TITLE to "Water bill"))
        rig.session.keepGate.refresh() shouldBe true
        refuse()
        rig.session.content.bakeInPlace(original) shouldBe BakeOutcome.Baked
        return original
    }

    private suspend fun keptOf(rig: AppSessionRig): List<String> =
        rig.fs.listAllUnder(NpnPaths.KEEP_DIR).mapNotNull { NpnPaths.Keep.parse(it.relPath)?.first }

    /**
     * Refuses the keep store's next copies: [throwing] of them by an I/O failure, [unverified] of them
     * by a copy that does not read back as the bytes it copied.
     */
    private class KeepRefusals {
        @Volatile var throwing = 0

        @Volatile var unverified = 0

        fun over(fs: LibraryFileSystem): LibraryFileSystem =
            object : LibraryFileSystem by fs {
                override suspend fun copyOnce(
                    fromRelPath: String,
                    toRelPath: String,
                ) {
                    if (staging(toRelPath) && throwing > 0) {
                        throwing--
                        throw IOException("Injected keep store copy failure")
                    }
                    fs.copyOnce(fromRelPath, toRelPath)
                }

                override suspend fun sha256(relPath: String): String {
                    if (staging(relPath) && unverified > 0) {
                        unverified--
                        return "0".repeat(SHA256_HEX)
                    }
                    return fs.sha256(relPath)
                }
            }

        private fun staging(path: String) = NpnPaths.Temp.kindOf(path) == NpnPaths.Temp.Kind.KEEP_STAGING

        private companion object {
            const val SHA256_HEX = 64
        }
    }
}
