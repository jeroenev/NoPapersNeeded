package dev.npn.core.xmp

import dev.npn.core.fs.BytesFile
import dev.npn.core.fs.DocumentFacts
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.OpenFile
import dev.npn.core.fs.TempDirTest
import dev.npn.core.fs.collectedIfWhole
import dev.npn.core.fs.custodyOver
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.pdf.PdfFixtures
import dev.npn.core.util.NpnLog
import dev.npn.core.util.RecordingLog
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertFailsWith

class BakeServiceTest : TempDirTest("npn-bake-test") {
    private val io = PdfBoxXmpIO()

    private fun fixturePdf(): ByteArray {
        PDDocument().use { doc ->
            doc.addPage(PDPage())
            val out = ByteArrayOutputStream()
            doc.save(out)
            return out.toByteArray()
        }
    }

    /** Writes [bytes] at `doc.pdf`, the document every test bakes, and returns their hash. */
    private suspend fun stage(bytes: ByteArray = fixturePdf()): String {
        fs.writeBytesOnce("doc.pdf", bytes)
        return fs.sha256("doc.pdf")
    }

    /** Bakes a tag into `doc.pdf`, read as [oldSha], through [service]; fails if it emits a relink, however it ends. */
    private suspend fun bakeWithoutRelink(
        service: BakeService,
        oldSha: String,
    ): String? {
        var relinked = false
        try {
            return service.bakeInPlace("doc.pdf", oldSha, xmp(tags = listOf("t"))) { _, _ -> relinked = true }
        } finally {
            withClue("relink emitted") { relinked.shouldBeFalse() }
        }
    }

    @Test
    fun aBakedCopyDoesNotTouchTheLibraryFile() =
        runTest {
            fs.writeBytesOnce("doc.pdf", fixturePdf())
            val before = fs.readBytes("doc.pdf")
            val docId = sha256Bytes(before)
            val data = xmp(tags = listOf("t"), documentId = docId)

            val service = BakeService(fs, io, custodyOver(fs))
            val baked = collectedIfWhole { service.bakeTo("doc.pdf", docId, data, it) }.shouldNotBeNull()

            // Library file unchanged.
            fs.readBytes("doc.pdf") shouldBe before
            // Baked copy carries metadata.
            val readXmp = io.readXmp(BytesFile(baked))
            readXmp.shouldNotBeNull()
            XmpParser.parse(readXmp).tags shouldBe listOf("t")
        }

    /** Another file at the document's path does not leave carrying the document's metadata. */
    @Test
    fun aBakedCopyOfAFileThatIsNotTheDocumentsGivesNothing() =
        runTest {
            fs.writeBytesOnce("doc.pdf", fixturePdf())
            val data = xmp(tags = listOf("t"), documentId = "a".repeat(64))

            BakeService(fs, io, custodyOver(fs))
                .bakeTo("doc.pdf", "a".repeat(64), data) { _, _ -> error("nothing to hand over") } shouldBe false
        }

    @Test
    fun bakeInPlaceRewritesFileAndEmitsRelink() =
        runTest {
            val oldSha = stage()

            var relinkOld: String? = null
            var relinkNew: String? = null
            val data = xmp(tags = listOf("filed", "acme"), reviewed = "true")
            val relinks = Relinks()

            val newSha =
                BakeService(fs, io, custodyOver(fs), facts = relinks)
                    .bakeInPlace("doc.pdf", oldSha, data) { old, new ->
                        relinkOld = old
                        relinkNew = new
                        relinks.successors[old] = new
                    }.shouldNotBeNull()

            // Relink called with correct shas.
            relinkOld shouldBe oldSha
            relinkNew shouldBe newSha
            (newSha != oldSha).shouldBeTrue()

            // File in place, at its own path, with new content parseable and carrying metadata +
            // documentId=oldSha.
            fs.sha256("doc.pdf") shouldBe newSha
            io.readXmp(BytesFile(fs.readBytes("doc.pdf"))) shouldBe
                XmpSerializer.serialize(data.copy(documentId = oldSha))

            // No temp litter, and the original moved aside is gone once the relink stands.
            noTempLitter().shouldBeTrue()
            noRecoveryLitter().shouldBeTrue()
        }

    /** The bake opens the document's file once and hashes that open file, and so it reads its rewrite back. */
    @Test
    fun aBakeOpensTheDocumentsFileOnceAndReadsNoneWhole() =
        runTest {
            val oldSha = stage()
            val counting = Counting(fs)

            val result =
                BakeService(
                    counting,
                    io,
                    custodyOver(counting),
                ).bakeInPlace("doc.pdf", oldSha, xmp(tags = listOf("t"))) { _, _ -> }

            result.shouldNotBeNull() shouldBe fs.sha256("doc.pdf")
            counting.calls shouldBe listOf("open doc.pdf", "open doc.pdf.npnbake.tmp")
        }

    /** A file that is not the document's is not baked as it: nothing is written and no relink emitted. */
    @Test
    fun aFileThatDoesNotHoldTheDocumentIsLeftAlone() =
        runTest {
            val other = fixturePdf()
            fs.writeBytesOnce("doc.pdf", other)
            bakeWithoutRelink(BakeService(fs, io, custodyOver(fs)), "0".repeat(64)) shouldBe null

            fs.readBytes("doc.pdf") shouldBe other
            noTempLitter().shouldBeTrue()
        }

    /** An export, or a bake, of a file written over in place while the rewrite reads it is another file's. */
    @Test
    fun aFileWrittenOverWhileTheRewriteReadsItIsNotBaked() =
        runTest {
            val original = fixturePdf()
            val other = PdfFixtures.embeddedTextPdf("another app's file, saved over the document")
            val overwriting =
                object : PdfXmpIO by io {
                    override suspend fun writeBaked(
                        pdf: OpenFile,
                        xmp: String,
                        keywords: List<String>,
                        title: String?,
                        sink: (ByteArray, Int) -> Unit,
                    ) {
                        Files.write(root.resolve("doc.pdf"), other)
                        io.writeBaked(pdf, xmp, keywords, title, sink)
                    }
                }
            val docId = stage(original)
            val baking = BakeService(fs, overwriting, custodyOver(fs))
            baking.bakeTo("doc.pdf", docId, xmp(tags = listOf("t"))) { _, _ -> } shouldBe false

            Files.write(root.resolve("doc.pdf"), original)
            bakeWithoutRelink(baking, docId) shouldBe null
            fs.readBytes("doc.pdf") shouldBe other
            noTempLitter().shouldBeTrue()
        }

    /**
     * Another file is written over the document's while the bake rewrites its copy: that file stays,
     * and the rewrite is removed instead of put in its place.
     */
    @Test
    fun aFileWrittenOverWhileItIsBakedIsLeftAlone() =
        runTest {
            val oldSha = stage()
            val other = "another app's file, written over the document".encodeToByteArray()
            val overwriting =
                object : LibraryFileSystem by fs {
                    override suspend fun writeChunkedOnce(
                        relPath: String,
                        write: suspend (sink: (ByteArray, Int) -> Unit) -> Unit,
                    ) {
                        fs.writeChunkedOnce(relPath, write)
                        if (relPath == NpnPaths.Temp.bakePath("doc.pdf")) {
                            fs.delete("doc.pdf")
                            fs.writeBytesOnce("doc.pdf", other)
                        }
                    }
                }
            bakeWithoutRelink(BakeService(overwriting, io, custodyOver(overwriting)), oldSha) shouldBe null

            fs.readBytes("doc.pdf") shouldBe other
            noTempLitter().shouldBeTrue()
        }

    /**
     * Another process or a sync tool replaces the document's file between the bake's last look at it
     * and its swap: the file it moved aside is not the document's, so it goes back where it was and
     * nothing is baked. Deleted instead, it could be the only copy of another device's version.
     */
    @Test
    fun aFileReplacedRightBeforeTheSwapIsPutBack() =
        runTest {
            val oldSha = stage()
            val other = "a sync tool's newer version, delivered just now".encodeToByteArray()
            val racing =
                object : LibraryFileSystem by fs {
                    var raced = false

                    /** The other version lands at the document's path right before the bake's first change there. */
                    suspend fun race(relPath: String) {
                        if (relPath != "doc.pdf" || raced) return
                        raced = true
                        fs.delete("doc.pdf")
                        fs.writeBytesOnce("doc.pdf", other)
                    }

                    override suspend fun move(
                        fromRelPath: String,
                        toRelPath: String,
                    ) {
                        race(fromRelPath)
                        fs.move(fromRelPath, toRelPath)
                    }

                    override suspend fun delete(relPath: String) {
                        race(relPath)
                        fs.delete(relPath)
                    }
                }
            bakeWithoutRelink(BakeService(racing, io, custodyOver(racing)), oldSha) shouldBe null

            fs.readBytes("doc.pdf") shouldBe other
            fs.listAllUnder("").none { it.name.startsWith(NpnPaths.Temp.RECOVERY_PREFIX) }.shouldBeTrue()
            noTempLitter().shouldBeTrue()
        }

    @Test
    fun bakeInPlaceVerifyFailureLeavesOriginalUntouched() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)

            // io that produces bytes that will not verify (strip metadata by returning a plain pdf).
            val brokenIo =
                object : PdfXmpIO {
                    override suspend fun readXmp(pdf: OpenFile): String? = io.readXmp(pdf)

                    override suspend fun writeBaked(
                        pdf: OpenFile,
                        xmp: String,
                        keywords: List<String>,
                        title: String?,
                        sink: (ByteArray, Int) -> Unit,
                    ) = fixturePdf().let { sink(it, it.size) } // valid pdf but no npn metadata: does not verify
                }

            assertFailsWith<BakeRefusedException> {
                bakeWithoutRelink(
                    BakeService(fs, brokenIo, custodyOver(fs)),
                    oldSha,
                )
            }

            // Original untouched.
            fs.readBytes("doc.pdf") shouldBe original
            fs.sha256("doc.pdf") shouldBe oldSha
            // Temp cleaned.
            noTempLitter().shouldBeTrue()
        }

    /**
     * The disk fills up while the baked bytes are written: that is why the bake failed, not a PDF that
     * cannot carry the metadata. The part written goes, and the document is as it was.
     */
    @Test
    fun aRewriteThatCannotBeWrittenFailsAsThatAndLeavesNothing() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)
            val full =
                object : LibraryFileSystem by fs {
                    override suspend fun writeChunkedOnce(
                        relPath: String,
                        write: suspend (sink: (ByteArray, Int) -> Unit) -> Unit,
                    ) = fs.writeChunkedOnce(relPath) { sink ->
                        write { bytes, length ->
                            sink(bytes, length / 2)
                            throw IOException("disk full")
                        }
                    }
                }

            assertFailsWith<IOException> { bakeWithoutRelink(BakeService(full, io, custodyOver(full)), oldSha) }
                .message shouldBe "disk full"

            fs.listAllUnder("").map { it.relPath } shouldBe listOf("doc.pdf")
            fs.readBytes("doc.pdf") shouldBe original
        }

    /**
     * What is on disk is not what was written (a failing disk), though it still is a PDF carrying the
     * metadata: the bake is refused, since its relink would name bytes the library does not hold.
     */
    @Test
    fun aRewriteThatDoesNotReadBackAsWrittenIsRefused() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)
            val corrupting =
                object : LibraryFileSystem by fs {
                    override suspend fun writeChunkedOnce(
                        relPath: String,
                        write: suspend (sink: (ByteArray, Int) -> Unit) -> Unit,
                    ) {
                        fs.writeChunkedOnce(relPath, write)
                        Files.write(root.resolve(relPath), "\n".encodeToByteArray(), StandardOpenOption.APPEND)
                    }
                }

            assertFailsWith<BakeRefusedException> {
                bakeWithoutRelink(BakeService(corrupting, io, custodyOver(corrupting)), oldSha)
            }

            fs.readBytes("doc.pdf") shouldBe original
            noTempLitter().shouldBeTrue()
        }

    /** The document's file cannot be looked at again once the rewrite is written: the rewrite goes. */
    @Test
    fun aDocumentThatStopsReadingDuringItsBakeLeavesNoRewrite() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)
            var written = false
            val failing =
                object : LibraryFileSystem by fs {
                    override suspend fun writeChunkedOnce(
                        relPath: String,
                        write: suspend (sink: (ByteArray, Int) -> Unit) -> Unit,
                    ) {
                        fs.writeChunkedOnce(relPath, write)
                        written = true
                    }

                    override suspend fun stat(relPath: String) =
                        if (written && relPath == "doc.pdf") throw IOException("gone") else fs.stat(relPath)
                }

            assertFailsWith<IOException> { bakeWithoutRelink(BakeService(failing, io, custodyOver(failing)), oldSha) }

            written.shouldBeTrue()
            fs.listAllUnder("").map { it.relPath } shouldBe listOf("doc.pdf")
            fs.readBytes("doc.pdf") shouldBe original
        }

    /** A bake cancelled while it reads its rewrite back takes the rewrite with it. */
    @Test
    fun aBakeCancelledBeforeItsSwapLeavesNoRewrite() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)
            var bake: Job? = null
            val cancelling =
                object : LibraryFileSystem by fs {
                    override suspend fun openFile(relPath: String): OpenFile {
                        if (relPath.endsWith(".npnbake.tmp")) {
                            bake?.cancel()
                            yield()
                        }
                        return fs.openFile(relPath)
                    }
                }

            bake = launch { bakeWithoutRelink(BakeService(cancelling, io, custodyOver(cancelling)), oldSha) }
            bake.join()

            bake.isCancelled.shouldBeTrue()
            fs.listAllUnder("").map { it.relPath } shouldBe listOf("doc.pdf")
            fs.readBytes("doc.pdf") shouldBe original
        }

    @Test
    fun aFailedFinalMovePutsTheOriginalBytesBackAndEmitsNoRelink() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)
            val failingMove =
                object : LibraryFileSystem by fs {
                    override suspend fun move(
                        fromRelPath: String,
                        toRelPath: String,
                    ) = throw IOException("disk full")
                }

            assertFailsWith<IOException> {
                bakeWithoutRelink(
                    BakeService(failingMove, io, custodyOver(failingMove)),
                    oldSha,
                )
            }

            fs.sha256("doc.pdf") shouldBe oldSha
            noTempLitter().shouldBeTrue()
        }

    @Test
    fun aRelinkThatCannotBePublishedRestoresTheOriginalBytes() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)

            assertFailsWith<IOException> {
                BakeService(fs, io, custodyOver(fs)).bakeInPlace("doc.pdf", oldSha, xmp(tags = listOf("t"))) { _, _ ->
                    throw IOException("journal disk full")
                }
            }

            fs.readBytes("doc.pdf") shouldBe original
            fs.sha256("doc.pdf") shouldBe oldSha
            noTempLitter().shouldBeTrue()
        }

    /**
     * The document's file moved elsewhere between the bake's last look and its move aside (the app's
     * own path move, a sync tool, the user): the bake touched nothing, so it is refused with a
     * warning, not an error, and the file is where the other hand put it.
     */
    @Test
    fun aFileMovedAwayRightBeforeTheSwapIsARefusedBakeNotAnError() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)
            val log = RecordingLog()
            val racing =
                object : LibraryFileSystem by fs {
                    override suspend fun move(
                        fromRelPath: String,
                        toRelPath: String,
                    ) {
                        if (fromRelPath == "doc.pdf" &&
                            !fs.exists("elsewhere/doc.pdf")
                        ) {
                            fs.move("doc.pdf", "elsewhere/doc.pdf")
                        }
                        fs.move(fromRelPath, toRelPath)
                    }
                }
            assertFailsWith<Exception> { bakeWithoutRelink(BakeService(racing, io, custodyOver(racing), log), oldSha) }

            fs.readBytes("elsewhere/doc.pdf") shouldBe original
            fs.exists("doc.pdf").shouldBeFalse()
            noRecoveryLitter().shouldBeTrue()
            log.entries.none { it.level == NpnLog.Level.ERROR }.shouldBeTrue()
            log.entries
                .any { it.level == NpnLog.Level.WARN && "moved away before its bake" in it.message }
                .shouldBeTrue()
            log.entries.none { it.error is IllegalStateException }.shouldBeTrue()
        }

    /**
     * The same a moment later: the storage refused the move aside, and the other hand takes the
     * file right after the restore found it at its path (seed 52000014, a rename meanwhile). The bake
     * moved nothing, so the document is not lost, and this is no error either.
     */
    @Test
    fun aFileMovedAwayWhileARefusedSwapIsUndoneIsNotAnError() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)
            val log = RecordingLog()
            val racing =
                object : LibraryFileSystem by fs {
                    var refused = false

                    override suspend fun move(
                        fromRelPath: String,
                        toRelPath: String,
                    ) {
                        if (fromRelPath == "doc.pdf") {
                            refused = true
                            throw IOException("refused")
                        }
                        fs.move(fromRelPath, toRelPath)
                    }

                    override suspend fun sha256(relPath: String): String {
                        val hash = fs.sha256(relPath)
                        if (refused && relPath == "doc.pdf") fs.move("doc.pdf", "elsewhere/doc.pdf")
                        return hash
                    }
                }
            assertFailsWith<IOException> {
                bakeWithoutRelink(
                    BakeService(racing, io, custodyOver(racing), log),
                    oldSha,
                )
            }

            fs.readBytes("elsewhere/doc.pdf") shouldBe original
            noRecoveryLitter().shouldBeTrue()
            log.entries.none { it.level == NpnLog.Level.ERROR }.shouldBeTrue()
            log.entries
                .any { it.level == NpnLog.Level.WARN && "moved away before its bake" in it.message }
                .shouldBeTrue()
            log.entries.none { it.error is IllegalStateException }.shouldBeTrue()
        }

    @Test
    fun aFailedRelinkLeavesAnExternalReplacementAloneAndKeepsTheOriginalForRecovery() =
        runTest {
            val original = fixturePdf()
            val other = "a sync writer's unrelated replacement".encodeToByteArray()
            val oldSha = stage(original)
            val log = RecordingLog()

            assertFailsWith<IOException> {
                BakeService(
                    fs,
                    io,
                    custodyOver(fs),
                    log,
                ).bakeInPlace("doc.pdf", oldSha, xmp(tags = listOf("t"))) { _, _ ->
                    fs.delete("doc.pdf")
                    fs.writeBytesOnce("doc.pdf", other)
                    throw IOException("journal unavailable")
                }
            }

            fs.readBytes("doc.pdf") shouldBe other
            val recovery = fs.listAllUnder("").single { it.name.startsWith("npn-recovery-") }
            fs.readBytes(recovery.relPath) shouldBe original
            fs.sha256(recovery.relPath) shouldBe oldSha
            // Saved under a name the next rescan indexes: put right, so a warning. It names no path:
            // the log reaches the diagnostics bundle.
            log.entries.none { it.level == NpnLog.Level.ERROR }.shouldBeTrue()
            log.entries
                .any {
                    it.level == NpnLog.Level.WARN && "the original is at <document>" in it.message &&
                        recovery.relPath !in it.message && it.error is BakeDisplacedException
                }.shouldBeTrue()
        }

    /**
     * The move aside lands and reports a failure, the original goes back, and only then does another
     * process (a sync tool carrying another device's bake of the same document) replace the file at
     * the path. The restore did its part: what took the original afterwards is another hand's, so a
     * refused bake with no error, not "the original is on disk nowhere" (seed 4230002, 400 steps).
     */
    @Test
    fun aFileReplacedAfterTheOriginalWentBackIsNoError() =
        runTest {
            val oldSha = stage()
            val other = "another device's bake of the document".encodeToByteArray()
            val log = RecordingLog()
            val racing =
                object : LibraryFileSystem by fs {
                    override suspend fun move(
                        fromRelPath: String,
                        toRelPath: String,
                    ) {
                        fs.move(fromRelPath, toRelPath)
                        if (NpnPaths.Temp.isRecovery(toRelPath)) throw IOException("moved, then reported a failure")
                        if (NpnPaths.Temp.isRecovery(fromRelPath) && toRelPath == "doc.pdf") {
                            fs.delete("doc.pdf")
                            fs.writeBytesOnce("doc.pdf", other)
                        }
                    }
                }

            assertFailsWith<IOException> {
                BakeService(
                    racing,
                    io,
                    custodyOver(racing),
                    log,
                ).bakeInPlace("doc.pdf", oldSha, xmp(tags = listOf("t"))) { _, _ -> }
            }

            fs.readBytes("doc.pdf") shouldBe other
            log.entries.none { it.level == NpnLog.Level.ERROR }.shouldBeTrue()
            // The path holds neither version now, so the baked bytes stay, a leftover.
            fs.exists(NpnPaths.Temp.bakePath("doc.pdf")).shouldBeTrue()
        }

    /** The rename landed, but the provider reported a failure: undone, the document is back as it was. */
    @Test
    fun aMoveThatLandsAndThenFailsEndsWithTheOriginalBytesAndNoRelink() =
        runTest {
            val oldSha = stage()

            assertFailsWith<IOException> {
                bakeWithoutRelink(
                    BakeService(LandingMoveFails(fs), io, custodyOver(fs)),
                    oldSha,
                )
            }

            fs.sha256("doc.pdf") shouldBe oldSha
            noTempLitter().shouldBeTrue()
        }

    /**
     * Two faults: the move reports failure after landing, and putting the original back fails too.
     * The undo never deletes the only copy: the document path or the bake's temporary file still
     * holds the original or the baked bytes, and the original is under a recovery name.
     */
    @Test
    fun aFailedUndoOfAFailedMoveLeavesAVersionOfTheDocumentOnDisk() =
        runTest {
            val oldSha = stage()
            val failing = LandingMoveFails(fs, failWriteTo = "doc.pdf")
            val log = RecordingLog()

            assertFailsWith<IOException> {
                bakeWithoutRelink(
                    BakeService(failing, io, custodyOver(failing), log),
                    oldSha,
                )
            }

            val kept = listOf("doc.pdf", NpnPaths.Temp.bakePath("doc.pdf")).filter { holdsAVersion(it, oldSha) }
            kept.shouldNotBeEmpty()
            // A warning, as the original is saved under a recovery name the next rescan indexes; it
            // names no path, as the log reaches the diagnostics bundle.
            log.entries
                .any {
                    it.level == NpnLog.Level.WARN && "the original is at <document>" in it.message &&
                        kept.none(it.message::contains)
                }.shouldBeTrue()
            log.entries.none { it.level == NpnLog.Level.ERROR }.shouldBeTrue()
            val recovery = fs.listAllUnder("").single { it.name.startsWith(NpnPaths.Temp.RECOVERY_PREFIX) }
            fs.sha256(recovery.relPath) shouldBe oldSha
        }

    /**
     * The undo's parking move of the baked bytes reports failure without landing, so the document
     * path keeps them and the write of the original back cannot land either. The original is then
     * saved under a recovery name before the undo gives up: a double fault never loses it.
     */
    @Test
    fun aFailedParkOfTheBakedBytesSavesTheOriginalForRecovery() =
        runTest {
            val original = fixturePdf()
            val oldSha = stage(original)
            val failing = MoveRefused(fs, from = "doc.pdf", to = NpnPaths.Temp.bakePath("doc.pdf"))

            assertFailsWith<IOException> {
                BakeService(
                    failing,
                    io,
                    custodyOver(failing),
                ).bakeInPlace("doc.pdf", oldSha, xmp(tags = listOf("t"))) { _, _ ->
                    throw IOException("journal unavailable")
                }
            }

            // The path keeps the baked bytes (nothing moved away from it) ...
            fs.readBytes("doc.pdf") shouldNotBe original
            // ... and the original survives under a recovery name, as the branch that finds another
            // file there saves it.
            val recovery = fs.listAllUnder("").single { it.name.startsWith("npn-recovery-") }
            fs.readBytes(recovery.relPath) shouldBe original
            fs.sha256(recovery.relPath) shouldBe oldSha
        }

    /**
     * A bake cancelled while it swaps the files (right after the original went aside, or during the move)
     * ends consistent either way: baked and relinked, or the original with no relink. Never the
     * baked bytes without their relink, nor the document path empty.
     */
    @Test
    fun aBakeCancelledDuringTheSwapEndsBakedAndRelinkedOrUntouched() =
        runTest {
            for (step in CancelledDuring.Step.entries) {
                for (suspendAfterCancel in listOf(false, true)) {
                    val doc = "doc-$step-$suspendAfterCancel.pdf"
                    fs.writeBytesOnce(doc, fixturePdf())
                    val oldSha = fs.sha256(doc)
                    val cancelling = CancelledDuring(fs, doc, step, suspendAfterCancel)
                    var relink: Pair<String, String>? = null
                    val relinks = Relinks()

                    val bake =
                        launch {
                            BakeService(
                                cancelling,
                                io,
                                custodyOver(cancelling),
                                facts = relinks,
                            ).bakeInPlace(doc, oldSha, xmp(tags = listOf("t"))) { old, new ->
                                relink = old to new
                                relinks.successors[old] = new
                            }
                        }
                    cancelling.job = bake
                    bake.join()

                    withClue("$step, suspending after the cancel: $suspendAfterCancel") {
                        fs.exists(doc).shouldBeTrue()
                        val now = fs.sha256(doc)
                        if (relink == null) now shouldBe oldSha else relink shouldBe (oldSha to now)
                        noTempLitter().shouldBeTrue()
                        noRecoveryLitter().shouldBeTrue()
                    }
                }
            }
        }

    @Test
    fun bakeInPlaceInvalidBytesThrowsAndLeavesOriginal() =
        runTest {
            // Not a valid PDF: writeBaked itself throws before any file rewrite.
            fs.writeBytesOnce("doc.pdf", "not a pdf".encodeToByteArray())
            val before = fs.readBytes("doc.pdf")

            assertFailsWith<BakeRefusedException> {
                BakeService(
                    fs,
                    io,
                    custodyOver(fs),
                ).bakeInPlace("doc.pdf", sha256Bytes(before), xmp(tags = listOf("t"))) { _, _ -> }
            }
            fs.readBytes("doc.pdf") shouldBe before
            noTempLitter().shouldBeTrue()
        }

    /** Whether no file under a recovery name is left: the original a bake moved aside went back, or went. */
    private fun noRecoveryLitter(): Boolean =
        Files.walk(root).use { stream ->
            stream.noneMatch { p -> p.fileName?.toString()?.startsWith(NpnPaths.Temp.RECOVERY_PREFIX) == true }
        }

    private fun noTempLitter(): Boolean {
        var litter = 0
        Files.walk(root).use { stream ->
            stream.forEach { p ->
                if (p.fileName?.toString()?.endsWith(".npnbake.tmp") == true) litter++
            }
        }
        return litter == 0
    }

    /** Whether [path] holds the document [oldSha] names: its original bytes, or their baked version. */
    private suspend fun holdsAVersion(
        path: String,
        oldSha: String,
    ): Boolean {
        if (!fs.exists(path)) return false
        if (fs.sha256(path) == oldSha) return true
        val xmp = io.readXmp(BytesFile(fs.readBytes(path))) ?: return false
        return XmpParser.parse(xmp).documentId == oldSha
    }

    /** [fs] recording every PDF opened, read whole or hashed by path: `open <path>`, `read <path>`, `sha256 <path>`. */
    private class Counting(
        private val fs: LibraryFileSystem,
    ) : LibraryFileSystem by fs {
        val calls = ArrayList<String>()

        /** A document, or the baked bytes that are to replace one. */
        private fun isPdf(relPath: String) = NpnPaths.isPdf(relPath.removeSuffix(".npnbake.tmp"))

        override suspend fun readBytes(relPath: String): ByteArray {
            if (isPdf(relPath)) calls += "read $relPath"
            return fs.readBytes(relPath)
        }

        override suspend fun openFile(relPath: String): OpenFile {
            if (isPdf(relPath)) calls += "open $relPath"
            return fs.openFile(relPath)
        }

        override suspend fun sha256(relPath: String): String {
            if (isPdf(relPath)) calls += "sha256 $relPath"
            return fs.sha256(relPath)
        }
    }

    /**
     * [fs] whose move from [from] to [to] reports failure without landing, as a provider that never
     * started it.
     */
    private class MoveRefused(
        private val fs: LibraryFileSystem,
        private val from: String,
        private val to: String,
    ) : LibraryFileSystem by fs {
        override suspend fun move(
            fromRelPath: String,
            toRelPath: String,
        ) {
            if (fromRelPath == from && toRelPath == to) throw IOException("move refused")
            fs.move(fromRelPath, toRelPath)
        }
    }

    /**
     * [fs] whose every move lands and then reports failure, as a provider that renamed the file and
     * then threw; a write to [failWriteTo] fails, as on a full disk, and so does a move to it,
     * without landing.
     */
    private class LandingMoveFails(
        private val fs: LibraryFileSystem,
        private val failWriteTo: String? = null,
    ) : LibraryFileSystem by fs {
        override suspend fun move(
            fromRelPath: String,
            toRelPath: String,
        ) {
            if (toRelPath == failWriteTo) throw IOException("disk full")
            fs.move(fromRelPath, toRelPath)
            throw IOException("moved, then reported a failure")
        }

        override suspend fun writeBytesOnce(
            relPath: String,
            bytes: ByteArray,
        ) {
            if (relPath == failWriteTo) throw IOException("disk full")
            fs.writeBytesOnce(relPath, bytes)
        }
    }

    /**
     * [fs] that cancels [job] as [step] completes on [doc]: either the call still returns (the
     * cancellation arrived while a blocking call ran), or it then suspends, where a cancellable
     * caller sees the cancellation.
     */
    private class CancelledDuring(
        private val fs: LibraryFileSystem,
        private val doc: String,
        private val step: Step,
        private val suspendAfterCancel: Boolean,
    ) : LibraryFileSystem by fs {
        enum class Step { ASIDE, MOVE }

        lateinit var job: Job

        override suspend fun move(
            fromRelPath: String,
            toRelPath: String,
        ) {
            fs.move(fromRelPath, toRelPath)
            if (step == Step.ASIDE && fromRelPath == doc) cancel()
            if (step == Step.MOVE && toRelPath == doc) cancel()
        }

        private suspend fun cancel() {
            job.cancel()
            if (suspendAfterCancel) yield()
        }
    }
}

/**
 * A journal that has the relinks the bakes under test emit, as the session's has once a bake's relink
 * stands: what the bake deletes its original by ([dev.npn.core.fs.DeleteGate]).
 */
private class Relinks : DocumentFacts {
    val successors = HashMap<String, String>()

    override suspend fun isDeleted(docId: String) = false

    override suspend fun isTrashed(docId: String) = false

    override suspend fun successorOf(docId: String) = successors[docId] ?: docId
}
