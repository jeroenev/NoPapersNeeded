package dev.npn.core.sync

import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.fs.trashEntries
import dev.npn.core.fs.withNameToken
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files
import kotlin.test.Test

/**
 * An upload cut short on a backend that writes in place, whose partial file nothing removed at the
 * time (S7 of `docs/SYNC_QUALIFICATION.md`, issue #38): the app was killed, or the remote could not
 * be reached for the cleanup.
 */
internal class SyncCutShortUploadTest : SyncEngineTestBase() {
    @Test
    fun aPassKilledDuringAnUploadLeavesNoStrayCopy() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "killed-mid-upload")
            cluster.killDuringUpload("inbox/cut.pdf")

            cluster
                .restart("install-a")
                .session
                .syncCompleted()
                .errors
                .shouldBeEmpty()
            cluster.converge()

            cluster.holdsOnly(doc, "inbox/cut.pdf")
        }

    /** As above, for a part longer than one read of the library's file. */
    @Test
    fun aLargeDocumentCutShortLeavesNoStrayCopy() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "scan ".repeat(LARGE_REPEATS))
            cluster.killDuringUpload("inbox/cut.pdf")
            cluster.restart("install-a")

            cluster.converge()

            cluster.holdsOnly(doc, "inbox/cut.pdf")
        }

    @Test
    fun anUploadCutShortByARemoteThatStaysUnreachableLeavesNoStrayCopy() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "unreachable-cleanup")
            cluster.remote.dropDuringUploads += "inbox/cut.pdf"
            cluster.a.session.sync
                .syncNow()
            cluster.remote.exists("inbox/cut.pdf").shouldBeTrue()
            cluster.remote.dropDuringUploads.clear()
            cluster.remote.unreachable = false

            cluster.converge()

            cluster.holdsOnly(doc, "inbox/cut.pdf")
        }

    @Test
    fun aDeleteOfThePartThatFailsIsTriedAgain() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "cleanup-fails-too")
            cluster.killDuringUpload("inbox/cut.pdf")
            val restarted = cluster.restart("install-a")
            cluster.remote.onceBeforeStat("inbox/cut.pdf") { cluster.remote.unreachable = true }

            restarted.session
                .syncCompleted()
                .errors
                .shouldNotBeEmpty()
            cluster.remote.exists("inbox/cut.pdf").shouldBeTrue()
            restarted.accountPdfs() shouldHaveSize 1
            cluster.remote.unreachable = false

            cluster.converge()
            cluster.holdsOnly(doc, "inbox/cut.pdf")
        }

    @Test
    fun aDocumentRenamedAfterTheKillGoesUpUnderItsNewNameAlone() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "renamed-after-the-kill")
            cluster.killDuringUpload("inbox/cut.pdf")
            cluster
                .restart("install-a")
                .session.docLifecycle
                .renameFile(doc, "renamed.pdf")

            cluster.a.session.syncCompleted()
            cluster.converge()

            cluster.holdsOnly(doc, "inbox/renamed.pdf")
        }

    /**
     * An upload to a new name gives the library file that name first, which its row still lacks when
     * the next pass comes before a rescan.
     */
    @Test
    fun anUploadUnderACopysNameCutShortLeavesNoStrayCopy() =
        withCluster { cluster ->
            cluster.converge()
            val doc = cluster.a.importPdf("cut.pdf", "goes up under another name")
            val theirs = pdf("another tool's document at the name")
            val copy = withNameToken("inbox/cut.pdf", doc)
            cluster.remote.put("inbox/cut.pdf", theirs)
            cluster.killDuringUpload(copy)

            cluster.restart("install-a").session.syncCompleted()
            cluster.converge(allowConflicts = true)

            cluster.remote.paths().filter { it.endsWith(".pdf") } shouldContainExactlyInAnyOrder
                listOf("inbox/cut.pdf", copy)
            for (rig in cluster.rigs) {
                rig.accountPdfs() shouldHaveSize 2
                rig.fs.sha256(copy) shouldBe doc
            }
        }

    @Test
    fun aDocumentTrashedAfterTheKillLeavesNoPartOfItBehind() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "trashed-after-the-kill")
            cluster.killDuringUpload("inbox/cut.pdf")
            cluster
                .restart("install-a")
                .session.docLifecycle
                .trashDoc(doc)

            cluster.converge()

            cluster.trashHoldsOnly(doc)
        }

    /** Once every device reads the keep store, a trashed document's file is there, not in the trash. */
    @Test
    fun aDocumentInTheKeepStoreAfterTheKillLeavesNoPartOfItBehind() =
        withCluster { cluster ->
            // A alone in the library, so no device that never said it reads the store holds it back.
            cluster.retire(cluster.b)
            val doc = cluster.a.importPdf("cut.pdf", "kept-after-the-kill")
            cluster.killDuringUpload("inbox/cut.pdf")
            val restarted = cluster.restart("install-a")
            restarted.session.keepGate
                .refresh()
                .shouldBeTrue()
            restarted.session.docLifecycle
                .trashDoc(doc)
            restarted.fs.trashEntries().shouldBeEmpty()

            cluster.converge()

            cluster.remote
                .paths()
                .filter { it.endsWith(".pdf") }
                .shouldBeEmpty()
            for (rig in cluster.rigs) rig.accountPdfs().shouldBeEmpty()
        }

    /** The part of a trash entry is no other device's to take: its bytes are not its name's document. */
    @Test
    fun aTrashEntryCutShortIsNotTakenInByAnotherDevice() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "trash-seen-by-another-device")
            cluster.a.session.docLifecycle
                .trashDoc(doc)
            val entry =
                cluster.a.fs
                    .trashEntries()
                    .single()
                    .relPath
            cluster.killDuringUpload(entry)

            cluster.b.session
                .syncCompleted()
                .errors
                .map { it.path } shouldContainExactlyInAnyOrder listOf(entry)
            cluster.b.fs
                .trashEntries()
                .shouldBeEmpty()
            cluster.restart("install-a")

            cluster.converge(members = listOf(cluster.a, cluster.b))
            cluster.trashHoldsOnly(doc)
        }

    @Test
    fun aTrashEntryCutShortGoesUpWhole() =
        withCluster { cluster ->
            // Trashed before any sync, so the trash entry itself is what goes up.
            val doc = cluster.a.importPdf("cut.pdf", "trash-upload")
            cluster.a.session.docLifecycle
                .trashDoc(doc)
            val entry =
                cluster.a.fs
                    .trashEntries()
                    .single()
                    .relPath
            cluster.killDuringUpload(entry)
            cluster.restart("install-a")

            cluster.converge()

            cluster.remote.paths().filter { it.endsWith(".pdf") } shouldContainExactlyInAnyOrder listOf(entry)
            cluster.trashHoldsOnly(doc)
        }

    /** As above, for an entry this device's index has no document for. */
    @Test
    fun aTrashEntryNoRowOwnsCutShortGoesUpWhole() =
        withCluster { cluster ->
            val bytes = pdf("trash of a document the index does not have")
            val entry = NpnPaths.trashPath("unknown.pdf", sha256Bytes(bytes), NOW)
            cluster.a.writePdf(entry, bytes)
            cluster.killDuringUpload(entry)
            cluster.restart("install-a")

            cluster.converge()

            cluster.trashHoldsOnly(sha256Bytes(bytes))
        }

    /** Another tool's smaller file at the name the upload was cut short at: not the document's start. */
    @Test
    fun aSmallerFileThatIsNotTheDocumentsStartIsKept() =
        keepsWhatIsAtTheName("a document long enough to be the larger one", pdf("another tool's"))

    /** As above, and with no end marker, as another file still being uploaded there would be. */
    @Test
    fun anUnfinishedFileOfAnotherDocumentIsKept() =
        keepsWhatIsAtTheName("a document long enough to be the larger one", pdf("another").copyOf(PART_OF_ANOTHER))

    /** An incremental save appends, so an earlier version is the exact start of the later one. */
    @Test
    fun anEarlierVersionTheDocumentStartsWithIsKept() {
        val seed = "version one\n%%EOF\nsigned"
        val earlier = "%PDF-1.4\nversion one\n%%EOF\n".encodeToByteArray()
        pdf(seed).copyOf(earlier.size) shouldBe earlier
        keepsWhatIsAtTheName(seed, earlier)
    }

    /** With the document's own file changed since, nothing here is proven to hold the part's bytes. */
    @Test
    fun aPartOfADocumentThisDeviceNoLongerHoldsIsKept() =
        withCluster { cluster ->
            cluster.a.importPdf("cut.pdf", "changed-after-the-kill")
            cluster.killDuringUpload("inbox/cut.pdf")
            val part = cluster.remote.bytes("inbox/cut.pdf")
            val restarted = cluster.restart("install-a")
            restarted.writePdf("inbox/cut.pdf", part + "changed".encodeToByteArray())

            restarted.session.sync.syncNow()

            cluster.remote.bytes("inbox/cut.pdf") shouldBe part
        }

    /** Renamed between the pass's look at the library and the comparison: decided by the next pass. */
    @Test
    fun aPartOfADocumentMovedSinceTheSnapshotIsLeftForTheNextPass() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "moved-meanwhile")
            val part = cluster.a.fs.readBytes("inbox/cut.pdf")
            cluster.remote.put("inbox/cut.pdf", part.copyOf(part.size / 2))
            val manifest = SyncManifest(cluster.a.deviceDb.syncRemoteDao(), cluster.a.deviceDb.keyValueDao())
            manifest.recordUploads(mapOf("inbox/cut.pdf" to doc), NOW)
            val staging = DirectoryStaging(Files.createTempDirectory("npn-staging"))
            val resolver = DocumentResolver(cluster.a.fs, cluster.remote, staging, manifest, "install-a")
            val report = SyncReportBuilder(NOW)
            resolver.resolve(RemoteIndex(cluster.remote.list()), emptyList(), NOW, report) { _, _ -> }
            val seen =
                LocalDocument(
                    docId = doc,
                    relPath = "inbox/before-the-rename.pdf",
                    size = part.size.toLong(),
                    trashed = false,
                    deleted = false,
                    intent = null,
                    fileAtRelPath = true,
                    trashEntry = null,
                )
            cluster.a.fs.move("inbox/cut.pdf", "inbox/renamed.pdf")

            resolver.cutShortUploads(listOf(seen), NOW, report) shouldBe emptyMap()
            manifest["inbox/cut.pdf"]?.kind shouldBe ManifestKind.UPLOAD

            val next = seen.copy(relPath = "inbox/renamed.pdf")
            resolver.cutShortUploads(listOf(next), NOW, report) shouldBe
                mapOf("inbox/cut.pdf" to SyncAction.Replacement.Here(doc, "inbox/renamed.pdf"))
            resolver.cleanup()
        }

    /** Another device that sees a file its writer has not put a byte in yet takes nothing in. */
    @Test
    fun anEmptyRemoteFileIsNoDocument() =
        withCluster { cluster ->
            cluster.remote.put("inbox/started.pdf", ByteArray(0))

            cluster.converge()

            cluster.remote.exists("inbox/started.pdf").shouldBeTrue()
            for (rig in cluster.rigs) rig.accountPdfs().shouldBeEmpty()
        }

    /** Another device's upload that replaces the part right before its delete is left alone. */
    @Test
    fun aFileThatReplacesThePartBeforeItsDeleteIsKept() =
        withCluster { cluster ->
            cluster.a.importPdf("cut.pdf", "replaced-before-the-delete")
            cluster.killDuringUpload("inbox/cut.pdf")
            val other = pdf("another device's document, landed just now")
            val restarted = cluster.restart("install-a")
            cluster.remote.onceBeforeStat("inbox/cut.pdf") { cluster.remote.put("inbox/cut.pdf", other) }

            val report = restarted.session.syncCompleted()

            report.deletedRemote shouldBe 0
            report.conflicts.map { it.kind } shouldContain ConflictKind.REMOTE_CHANGED
            cluster.remote.bytes("inbox/cut.pdf") shouldBe other
            cluster.converge(allowConflicts = true)
            for (rig in cluster.rigs) rig.accountPdfs() shouldHaveSize 2
        }

    /** Hashing the library's copy takes a while, so what lands meanwhile is seen before the delete. */
    @Test
    fun aFileThatReplacesThePartWhileTheLibrarysCopyIsHashedIsKept() {
        val other = pdf("another device's document, landed during the hash")
        var hashing: () -> Unit = {}
        withPair(
            filesOnB = { files ->
                object : LibraryFileSystem by files {
                    override suspend fun sha256(relPath: String): String = files.sha256(relPath).also { hashing() }
                }
            },
        ) { pair ->
            pair.b.importPdf("cut.pdf", "replaced-while-hashed")
            pair.remote.dropDuringUploads += "inbox/cut.pdf"
            pair.b.session.sync
                .syncNow()
            pair.remote.dropDuringUploads.clear()
            pair.remote.unreachable = false
            hashing = {
                // The first hash after the part was fetched to compare is the one before its delete.
                if ("inbox/cut.pdf" in pair.remote.downloaded) {
                    hashing = {}
                    pair.remote.put("inbox/cut.pdf", other)
                }
            }

            pair.b.session
                .syncCompleted()
                .deletedRemote shouldBe 0

            pair.remote.bytes("inbox/cut.pdf") shouldBe other
        }
    }

    /** Of the part's size and time, but not its bytes, on a remote that reports their hash. */
    @Test
    fun aFileOfThePartsSizeAndTimeWithAnotherHashIsKept() =
        withCluster { cluster ->
            cluster.remote.reportsHashes = true
            cluster.a.importPdf("cut.pdf", "replaced-unseen-by-size-and-time")
            cluster.killDuringUpload("inbox/cut.pdf")
            val part = cluster.remote.list().single { it.path == "inbox/cut.pdf" }
            val other = ByteArray(part.size.toInt()) { 'x'.code.toByte() }
            val restarted = cluster.restart("install-a")
            cluster.remote.onceBeforeStat("inbox/cut.pdf") {
                cluster.remote.put("inbox/cut.pdf", other)
                cluster.remote.setMtime("inbox/cut.pdf", part.mtimeMillis)
            }

            restarted.session.syncCompleted().deletedRemote shouldBe 0

            cluster.remote.bytes("inbox/cut.pdf") shouldBe other
        }

    /**
     * The known limit: a device that sees the part before the one that left it returns has no way to
     * tell it from another tool's damaged PDF, so it keeps it as a document. The real one is not lost,
     * takes its own name, and no pass undoes another's.
     */
    @Test
    fun aPartAnotherDeviceInstalledFirstStaysACopy() =
        withCluster { cluster ->
            val doc = cluster.a.importPdf("cut.pdf", "seen-by-another-device-first")
            cluster.killDuringUpload("inbox/cut.pdf")
            cluster.b.session.syncCompleted()
            cluster.restart("install-a")

            cluster.converge(allowConflicts = true)

            cluster.remote.paths().filter { it.endsWith(".pdf") } shouldHaveSize 2
            for (rig in cluster.rigs) {
                rig.accountPdfs() shouldHaveSize 2
                rig.fs.sha256("inbox/cut.pdf") shouldBe doc
            }
        }

    /**
     * A's upload of the document [seed] is killed, and [other] is at its name when A returns: [other]
     * is a document of its own, in both libraries and on the remote beside A's.
     */
    private fun keepsWhatIsAtTheName(
        seed: String,
        other: ByteArray,
    ) = withCluster { cluster ->
        val doc = cluster.a.importPdf("cut.pdf", seed)
        cluster.killDuringUpload("inbox/cut.pdf")
        cluster.remote.put("inbox/cut.pdf", other)
        cluster.restart("install-a")

        cluster.converge(allowConflicts = true)

        val both = listOf(doc, sha256Bytes(other))
        cluster.remote
            .paths()
            .filter { it.endsWith(".pdf") }
            .map { sha256Bytes(cluster.remote.bytes(it)) } shouldContainExactlyInAnyOrder both
        for (rig in cluster.rigs) rig.accountPdfs().map { rig.fs.sha256(it) } shouldContainExactlyInAnyOrder both
    }

    /** Start a pass on A that dies halfway through the upload to [path], its partial file left there. */
    private suspend fun SyncCluster.killDuringUpload(path: String) {
        remote.cutThenBlockUploads += path
        coroutineScope {
            val pass = async { a.session.syncCompleted() }
            remote.uploadLanded.await()
            pass.cancelAndJoin()
        }
        remote.cutThenBlockUploads.clear()
        remote.exists(path).shouldBeTrue()
    }

    /** The remote and both devices hold [docId] at [path], and no other document. */
    private suspend fun SyncCluster.holdsOnly(
        docId: String,
        path: String,
    ) {
        remote.paths().filter { it.endsWith(".pdf") } shouldContainExactlyInAnyOrder listOf(path)
        for (rig in rigs) {
            rig.accountPdfs() shouldHaveSize 1
            rig.fs.sha256(path) shouldBe docId
        }
    }

    /** [docId] is in the trash, whole, on the remote and on the device that trashed it, and nowhere live. */
    private suspend fun SyncCluster.trashHoldsOnly(docId: String) {
        val pdfs = remote.paths().filter { it.endsWith(".pdf") }
        pdfs.filterNot { it.startsWith(NpnPaths.TRASH_DIR) }.shouldBeEmpty()
        pdfs.map { sha256Bytes(remote.bytes(it)) } shouldContainExactlyInAnyOrder listOf(docId)
        for (rig in rigs) {
            rig.accountPdfs().shouldBeEmpty()
            rig.fs.trashEntries().map { rig.fs.sha256(it.relPath) } shouldContainExactlyInAnyOrder listOf(docId)
        }
    }

    private companion object {
        /** Bytes of another PDF: past its header, before its end marker. */
        const val PART_OF_ANOTHER = 14

        /** Five bytes each: 2 MB, so half of it still takes several reads. */
        const val LARGE_REPEATS = 400_000
        const val NOW = 1_700_000_000_000L
    }
}
