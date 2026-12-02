package dev.npn.core.app

import dev.npn.core.fs.JvmLibraryFileSystem
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.PathExternalIo
import dev.npn.core.fs.TempFileSweep
import dev.npn.core.fs.libraryPdfs
import dev.npn.core.model.FieldKeys
import dev.npn.core.pdf.PdfFixtures
import dev.npn.core.util.NpnLog
import dev.npn.core.util.runCatchingCancellable
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * A keep store staging copy that a sync tool carries to another device while it is in use
 * (`.npn/keep/<xx>/.<sha>.<installation>.<nonce>.part`), which that device's temporary-file sweep at
 * the start of a session takes for stale by its backdated mtime, and whose delete the tool carries
 * back (#116). No path the writing device runs loses the store's copy.
 */
class KeepStagingSweepTest {
    private val peer: Path = Files.createTempDirectory("npn-peer")
    private val roundTrip = PeerSweepRoundTrip(peer)

    @AfterTest
    fun teardown() {
        peer.toFile().deleteRecursively()
    }

    /** A trash whose copy into the store is swept away stands, and the next rescan finishes it. */
    @Test
    fun aTrashWhoseStagingCopyIsSweptIsFinishedByTheNextRescan() =
        appSessionTest(files = roundTrip::over) { rig ->
            val doc = weekOld(rig, "a.pdf")
            keepOn(rig)

            roundTrip.armed = true
            runCatchingCancellable { rig.session.docLifecycle.trashDoc(doc) }
            roundTrip.sweptOnPeer shouldHaveSize 1
            keptOf(rig).shouldBeEmpty()
            rig.exists("a.pdf").shouldBeTrue()

            rig.session.rescan()

            keptOf(rig) shouldContainExactly listOf(doc)
            rig.exists("a.pdf").shouldBeFalse()
            rig.db
                .documentDao()
                .getByDocId(doc)
                ?.trashed shouldBe true
        }

    /**
     * A restore from the store whose staged copy is swept away fails before it publishes the
     * restore, as the file goes into place first (#87): the document stays in the trash with its
     * copy in the store, and restoring it again brings it back.
     */
    @Test
    fun aRestoreWhoseStagingCopyIsSweptStaysInTheTrashUntilRetried() =
        appSessionTest(files = roundTrip::over) { rig ->
            val doc = weekOld(rig, "a.pdf")
            keepOn(rig)
            rig.session.docLifecycle.trashDoc(doc)
            keptOf(rig) shouldContainExactly listOf(doc)

            roundTrip.armed = true
            runCatchingCancellable { rig.session.docLifecycle.restoreDoc(doc) }.isFailure.shouldBeTrue()
            roundTrip.sweptOnPeer shouldHaveSize 1

            rig.session.rescan()

            rig.exists("a.pdf").shouldBeFalse()
            keptOf(rig) shouldContainExactly listOf(doc)
            rig.db
                .documentDao()
                .getByDocId(doc)
                ?.trashed shouldBe true

            rig.session.docLifecycle.restoreDoc(doc)

            rig.fs.sha256("a.pdf") shouldBe doc
            rig.db
                .documentDao()
                .getByDocId(doc)
                ?.let { !it.trashed && !it.missing } shouldBe true
        }

    /**
     * A bake keeps its original in the store before it deletes it, once the relink stands. One whose
     * copy into the store is swept away leaves the original under its recovery name with its intent
     * open, and the next rescan's recovery keeps it, then deletes it.
     */
    @Test
    fun aBakesOriginalWhoseStagingCopyIsSweptIsKeptByTheNextRescan() =
        appSessionTest(files = roundTrip::over) { rig ->
            val original = weekOld(rig, "a.pdf")
            rig.session.meta.applyEdits(listOf(original), fields = mapOf(FieldKeys.TITLE to "Water bill"))
            keepOn(rig)

            roundTrip.armed = true
            rig.session.content.bakeInPlace(original) shouldBe BakeOutcome.Baked
            roundTrip.sweptOnPeer shouldHaveSize 1
            keptOf(rig).shouldBeEmpty()
            rig.fs
                .libraryPdfs()
                .filter(NpnPaths.Temp::isRecovery)
                .shouldHaveSize(1)

            rig.session.rescan()

            keptOf(rig) shouldContainExactly listOf(original)
            rig.fs.libraryPdfs() shouldContainExactly listOf("a.pdf")
        }

    /** A document at [path] last written a week ago, as most are by the time they are trashed or baked. */
    private suspend fun weekOld(
        rig: AppSessionRig,
        path: String,
    ): String {
        rig.writePdf(path, PdfFixtures.embeddedTextPdf("scanned last week: $path"))
        Files.setLastModifiedTime(rig.libRoot.resolve(path), FileTime.fromMillis(roundTrip.now - WEEK))
        rig.session.rescan()
        return rig.docId(path)
    }

    private suspend fun keepOn(rig: AppSessionRig) =
        rig.session.keepGate
            .refresh()
            .shouldBeTrue()

    private suspend fun keptOf(rig: AppSessionRig): List<String> =
        rig.fs.listAllUnder(NpnPaths.KEEP_DIR).mapNotNull { NpnPaths.Keep.parse(it.relPath)?.first }

    /**
     * While [armed], carries the next keep store staging copy to a peer folder, mtime and all, right
     * before it is published or moved into place; runs the peer's first sweep of a session there; and
     * carries a delete it made back here, as a sync tool would whose scan caught the copy in use.
     */
    private class PeerSweepRoundTrip(
        root: Path,
    ) {
        private val peer = JvmLibraryFileSystem(root, PathExternalIo)
        val now: Long = System.currentTimeMillis()
        val sweptOnPeer = mutableListOf<String>()

        @Volatile var armed = false

        fun over(fs: LibraryFileSystem): LibraryFileSystem =
            object : LibraryFileSystem by fs {
                override suspend fun publishVerifiedObjectOnce(
                    stagingPath: String,
                    canonicalPath: String,
                    expectedHash: String,
                ) {
                    carryAndSweep(fs, stagingPath)
                    fs.publishVerifiedObjectOnce(stagingPath, canonicalPath, expectedHash)
                }

                override suspend fun move(
                    fromRelPath: String,
                    toRelPath: String,
                ) {
                    carryAndSweep(fs, fromRelPath)
                    fs.move(fromRelPath, toRelPath)
                }
            }

        private suspend fun carryAndSweep(
            fs: LibraryFileSystem,
            staging: String,
        ) {
            if (!armed || NpnPaths.Temp.kindOf(staging) != NpnPaths.Temp.Kind.KEEP_STAGING) return
            armed = false
            val mtime = fs.stat(staging)?.mtimeMillis ?: return
            peer.writeBytesOnce(staging, fs.readBytes(staging))
            peer.setModifiedTime(staging, mtime)
            TempFileSweep(peer, NpnLog.None).sweep(emptyList(), now)
            if (!peer.exists(staging)) {
                sweptOnPeer += staging
                fs.delete(staging)
            }
        }
    }

    private companion object {
        const val WEEK = 7L * 24 * 60 * 60 * 1000
    }
}
