package dev.npn.core.xmp

import dev.npn.core.fs.DeleteAuthority
import dev.npn.core.fs.DeleteGate
import dev.npn.core.fs.DocumentCustody
import dev.npn.core.fs.DocumentFacts
import dev.npn.core.fs.FileMeta
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.OpenFile
import dev.npn.core.fs.Sha256Digest
import dev.npn.core.fs.hasStoredStat
import dev.npn.core.fs.holds
import dev.npn.core.fs.toHexLower
import dev.npn.core.fs.withDocument
import dev.npn.core.util.NpnLog
import dev.npn.core.util.Sensitive.Kind.DOCUMENT
import dev.npn.core.util.Sensitive.Kind.FOLDER
import dev.npn.core.util.error
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.runLogged
import dev.npn.core.util.sensitive
import dev.npn.core.util.warn
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The PDF cannot carry baked metadata, or the rewrite did not verify; the library file is untouched. */
internal class BakeRefusedException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Another process put its own file at a bake's path while the bake was undone: that file stays, and
 * the original is kept under a recovery name the next rescan indexes. A race, not a bug.
 */
internal class BakeDisplacedException(
    message: String,
) : IllegalStateException(message)

/** [sink], keeping why it [failure]d first, so that a write's failure is told from the bake's own. */
internal class WatchedSink(
    private val sink: (ByteArray, Int) -> Unit,
) : (ByteArray, Int) -> Unit {
    var failure: Exception? = null
        private set

    override fun invoke(
        bytes: ByteArray,
        length: Int,
    ) {
        try {
            sink(bytes, length)
        } catch (failed: Exception) {
            failure = failure ?: failed
            throw failed
        }
    }
}

/**
 * Orchestrates XMP baking on top of a [LibraryFileSystem] and a [PdfXmpIO].
 *
 * Two flows:
 * - [bakeTo]: export/share path. Streams a baked copy; the library file is never touched.
 * - [bakeInPlace]: explicit, user-invoked rewrite of the library file, followed by a relink so
 *   document identity (the sha256) follows the new bytes.
 *
 * This class holds no journal dependency. The relink is emitted through the [emitRelink]
 * lambda supplied by the caller, which is the decoupling point: the caller wires it to
 * [dev.npn.core.app.BakeRelink] (a `relink` [dev.npn.core.journal.JournalOp]) without this package
 * importing the journal.
 */
internal class BakeService(
    private val fs: LibraryFileSystem,
    private val io: PdfXmpIO,
    /**
     * Keeps a bake's original safe: aside during the swap, where the session's rescans leave it to the
     * bake, noted so that a crash is settled at the next open, and in the keep store once superseded.
     */
    private val custody: DocumentCustody,
    private val log: NpnLog = NpnLog.None,
    /**
     * Whether the library shows the document whose id is this hash while no file at its row's path
     * holds its bytes: a leftover temporary file holding them may be its only copy
     * ([setAsideLeftover]). Answered by the caller, as the relink is, so this package reads no journal.
     */
    private val shownWithoutItsFile: suspend (String) -> Boolean = { false },
    /**
     * What the journal says of a document, for the original's delete once the bake's relink
     * stands ([DeleteGate]); answered by the caller, as the relink is. Without it the original stays
     * under its recovery name, which a rescan removes once the relink stands.
     */
    facts: DocumentFacts = DocumentFacts.None,
) {
    private val gate = DeleteGate(fs)
    private val superseded = DeleteAuthority.Superseded(facts)

    /**
     * Stream a copy of the document [docId]'s file at [relPath] with [data] baked in into [sink].
     * False when the file there is not the document's, or stopped being it while it was read: what
     * [sink] got must then be thrown away, as another file would leave carrying this document's
     * metadata. The library file is not modified. The document id, when present in [data], is written
     * verbatim (callers typically set it to [docId]).
     */
    suspend fun bakeTo(
        relPath: String,
        docId: String,
        data: NpnXmpData,
        sink: (ByteArray, Int) -> Unit,
    ): Boolean = fs.withDocument(relPath, docId) { bake(it.file, data, sink) } != null

    /** Merge [data] into the XMP already in [src] and write a copy with it, the keywords and title to [sink]. */
    private suspend fun bake(
        src: OpenFile,
        data: NpnXmpData,
        sink: (ByteArray, Int) -> Unit,
    ) {
        val effective = XmpMerger.merge(io.readXmp(src), data)
        io.writeBaked(src, XmpSerializer.serialize(effective), data.tags, effective.title, sink)
    }

    /**
     * Write [src], the file of the document at [norm], to [tmpPath] with [data] baked in, and return
     * the SHA-256 of what was written. [BakeRefusedException] says the PDF cannot carry it; a file
     * that stopped reading and a write that failed (a full disk) fail as themselves.
     */
    private suspend fun writeBaked(
        src: OpenFile,
        data: NpnXmpData,
        norm: String,
        tmpPath: String,
    ): String {
        val digest = Sha256Digest()
        fs.writeChunkedOnce(tmpPath) { sink ->
            val out =
                WatchedSink { bytes, length ->
                    digest.update(bytes, 0, length)
                    sink(bytes, length)
                }
            runCatchingCancellable { bake(src, data, out) }.onFailure {
                out.failure?.let { unwritten -> throw unwritten }
                // Read again first: a file that stopped reading fails here, as itself.
                src.sha256()
                throw BakeRefusedException("$norm cannot carry baked metadata", it)
            }
        }
        return digest.digest().toHexLower()
    }

    /**
     * Bake the file of the document [docId] at [norm] into [tmpPath] and return the SHA-256 the file
     * there reads back with, or null when [norm] is not, or no longer, the document's. However it ends
     * without that hash (a file that stopped reading, a cancelled bake), [tmpPath] does not stay.
     */
    private suspend fun verifiedBake(
        norm: String,
        docId: String,
        data: NpnXmpData,
        tmpPath: String,
    ): String? {
        // Clear any stale temp from a prior interrupted bake so the write does not fail; one that
        // cannot be read stays, and this bake fails with that.
        if (fs.exists(tmpPath)) setAsideLeftover(norm, tmpPath)
        var verified = false
        try {
            val newSha =
                fs.withDocument(norm, docId) { writeBaked(it.file, data, norm, tmpPath) } ?: return null
            // Verify by re-reading the temp file (round-trips through the real filesystem).
            verified =
                runCatchingCancellable {
                    fs.openFile(tmpPath).use { it.sha256() == newSha && carriesNpnMetadata(it) }
                }.getOrDefault(false)
            if (!verified) {
                throw BakeRefusedException("Bake verification failed for $norm; original left untouched")
            }
            return newSha
        } finally {
            if (!verified) {
                withContext(NonCancellable) {
                    // Left behind, the next bake of this document removes it first.
                    log.runLogged("Removing the unfinished bake of ${sensitive(norm, DOCUMENT)}") {
                        if (fs.exists(tmpPath)) setAsideLeftover(norm, tmpPath)
                    }
                }
            }
        }
    }

    /**
     * Rewrite the library file at [relPath], the document [docId]'s, with baked metadata, then emit
     * a relink from [docId] to the new sha256. Returns null, with nothing written or relinked, when
     * the file is not the document's: its bytes do not hash to [docId], or it changed before the swap.
     *
     * Sequence: open the file and check its hash -> write the baked bytes made from it to a sibling
     * temp file, hashing them on the way -> check the file still holds the document -> re-read the
     * temp and verify it is what was written and carries our metadata -> re-stat the original -> move
     * it aside, under a recovery name -> check it hashes to [docId] -> move the temp into its path ->
     * [emitRelink] (skipped when the bytes came out identical) -> delete the original aside. The new
     * sha256 is that of the verified bytes.
     *
     * The bake only replaces the bytes it read and proved to be the document's: another app or a
     * sync tool may write over the file at any point, so the file goes only while it still has the
     * size and mtime it had when it was read, and only once what was moved aside hashes to the
     * document, since the file can be replaced between that stat and the move. Otherwise the file
     * moved aside goes back, the temp is removed and nothing is swapped.
     *
     * Atomicity compromise: [LibraryFileSystem.move] refuses to overwrite an existing target
     * (fail-if-exists, required for the write-once invariant elsewhere), and that is all it offers:
     * there is no atomic replace. So the swap is move-aside-then-move, leaving a small window where the original path
     * does not exist; the original is under its recovery name (an ordinary, indexable PDF) and the
     * baked bytes in the temp file (`*.npnbake.tmp`) throughout, and a crash there leaves both. Until
     * the swap ends the recovery name is held ([DocumentCustody.settingAside]): a rescan of the session that lists
     * the original there leaves it to the bake, rather than move it on to the document's path while
     * the bake restores or deletes it. The
     * swap and the relink run to their end even when the bake is cancelled: cut short, the baked
     * bytes could be left in place without their relink. A failed swap is undone ([restoreOriginal])
     * and rethrown: the document keeps its hash, so no relink is owed.
     *
     * [emitRelink] must throw only when no relink was published: failures after publication are
     * recovered or logged by the caller, since the baked bytes then belong to their new identity.
     * A relink that cannot be published is undone as a failed swap is.
     *
     * A PDF that cannot carry the metadata, or a rewrite that does not verify, throws
     * [BakeRefusedException]: the temp file is removed and the original is left untouched.
     *
     * Returns the sha256 of the baked bytes now at [relPath], or null when the file there was not
     * the document's (or stopped being it before the swap) and nothing was baked.
     */
    suspend fun bakeInPlace(
        relPath: String,
        docId: String,
        data: NpnXmpData,
        emitRelink: suspend (oldSha256: String, newSha256: String) -> Unit,
    ): String? {
        val norm = NpnPaths.normalize(relPath)
        // Taken before the read, so a file written to during or after it no longer matches.
        val read = fs.stat(norm)?.takeIf { !it.isDirectory } ?: return null
        // Ensure documentId reflects the pre-bake identity when the caller did not set one.
        val effectiveData = if (data.documentId == null) data.copy(documentId = docId) else data
        val tmpPath = NpnPaths.Temp.bakePath(norm)
        val newSha = verifiedBake(norm, docId, effectiveData, tmpPath) ?: return null

        return withContext(NonCancellable) {
            // Only the file that was read goes: same size and mtime as then.
            if (fs.stat(norm) != read) {
                log.runLogged("Removing the bake of ${sensitive(norm, DOCUMENT)}, written over since it was read") {
                    setAsideLeftover(norm, tmpPath)
                }
                return@withContext null
            }
            // Non-atomic replace: move the original aside, then the temp into place. Aside, not
            // deleted: another process or a sync tool may have put its own file at the path since the
            // stat above, and only the document's own bytes may go. Kept under an ordinary recovery
            // name until the relink stands, so a crash in between loses nothing.
            custody.settingAside(docId, norm, newSha) { original ->
                val aside = original.path
                var standing = false
                var movedAside = false
                try {
                    fs.move(norm, aside)
                    movedAside = true
                    if (!holdsWhatWasRead(aside, read, docId)) {
                        standing = true
                        putBack(norm, aside, tmpPath)
                        original.done()
                        return@settingAside null
                    }
                    fs.move(tmpPath, norm)
                    if (newSha != docId) emitRelink(docId, newSha)
                    standing = true
                } finally {
                    @Suppress("SuspendFunInFinallySection") // The whole block runs in NonCancellable.
                    if (!standing) {
                        restoreOriginal(norm, docId, newSha, tmpPath, aside, movedAside, read)
                        original.done()
                    }
                }
                // Kept a while first: the purge takes it once the relink is past the retention. One
                // the store did not take stays under its recovery name with its intent open, which
                // the next rescan's recovery settles: it keeps the original, then deletes it.
                if (newSha != docId && !keptOriginal(norm, original)) return@settingAside newSha
                log.runLogged("Removing the original of ${sensitive(norm, DOCUMENT)} after its bake") {
                    // Superseded by the relink; or, a bake that changed no byte, the same bytes as in place.
                    val authority = if (newSha != docId) superseded else DeleteAuthority.ExtraCopy(norm)
                    gate.reap(aside, docId, authority, read)
                }
                // An original left aside by a failure here is the rescan's, as before intents.
                original.done()
                newSha
            }
        }
    }

    /**
     * Whether [original], superseded by a bake at [norm], may go ([DocumentCustody.keptIfWritten]).
     * One that could not be kept is left to its intent's recovery.
     */
    private suspend fun keptOriginal(
        norm: String,
        original: DocumentCustody.OriginalAside,
    ): Boolean {
        val kept =
            log.runLogged("Keeping the original of ${sensitive(norm, DOCUMENT)} in the keep store") {
                original.kept()
            } == true
        if (!kept) log.warn("The original of ${sensitive(norm, DOCUMENT)} stays aside until a rescan keeps it")
        return kept
    }

    /**
     * Clear the temporary file [tmpPath] of a bake at [norm]: this bake's own, which it gives up, or
     * one an earlier bake left (interrupted or undone here, or another device's that a sync tool
     * carried here), of this document or of another one that had this path then. Its bytes may be the
     * only copy of a document the library shows: a bake undone after its relink landed parks them
     * there (seeds 4230199 and 4240158), and another device's bake of the same document can make the
     * same bytes and relink them (seed 5200390). Such a file goes aside under a recovery name beside
     * [norm], an ordinary one the next rescan indexes as that document's file. Any other is a spare (a
     * failed bake's output that no relink names, or bytes the document's own file holds) and is
     * deleted, so nothing the library does not show turns up as a document. One whose hash cannot be
     * read is neither: it stays, and the failure to read it is this call's, so a bake that needs the
     * path fails and a later one, or [dev.npn.core.fs.TempFileSweep], which keeps such a file too,
     * decides once it can be read.
     */
    private suspend fun setAsideLeftover(
        norm: String,
        tmpPath: String,
    ) {
        val held = fs.sha256(tmpPath)
        if (!shownWithoutItsFile(held)) {
            fs.delete(tmpPath)
            return
        }
        val aside = custody.recoveryPath(norm)
        fs.move(tmpPath, aside)
        log.warn(
            "${sensitive(tmpPath, DOCUMENT)} held the only copy of $held, which the library shows; " +
                "it is at ${sensitive(aside, DOCUMENT)} now",
        )
    }

    /**
     * Whether [path] holds the document [docId]'s bytes, as [read] (its file's stat when the bake
     * read it) still proves for a file a rename moved here ([hasStoredStat]); else by its hash.
     */
    private suspend fun holdsWhatWasRead(
        path: String,
        read: FileMeta,
        docId: String,
    ): Boolean {
        val now = fs.stat(path)?.takeIf { !it.isDirectory } ?: return false
        return now.hasStoredStat(read.size, read.mtimeMillis) || fs.holds(path, docId)
    }

    /**
     * The file moved aside from [norm] for a bake is not the document's: another process or a sync
     * tool wrote it there after the bake's last look. It goes back, and the bake's temp goes; where
     * the path was taken again meanwhile it stays under its recovery name, an ordinary indexable one.
     */
    private suspend fun putBack(
        norm: String,
        aside: String,
        tmpPath: String,
    ) {
        log.runLogged("Putting back the file at ${sensitive(norm, DOCUMENT)}, written over before its bake") {
            fs.move(aside, norm)
        }
        log.runLogged("Removing the bake of ${sensitive(norm, DOCUMENT)}, written over since it was read") {
            setAsideLeftover(norm, tmpPath)
        }
    }

    /** Whether [pdf] carries recognizable npn metadata: a `npn:documentId` or at least one `dc:subject` tag. */
    private suspend fun carriesNpnMetadata(pdf: OpenFile): Boolean {
        val data = XmpParser.parse(io.readXmp(pdf) ?: return false)
        return data.documentId != null || data.tags.isNotEmpty()
    }

    /**
     * Move the original from [aside] back to [norm] when [asideHolds] it, and fail unless [norm] then
     * holds [oldSha]: with the move's own failure where the storage refused it, an I/O failure like
     * the swap's, rather than a failed check. A rename keeps the original's size and mtime, which its
     * row still stores. One that reports a failure may still have landed: where the bytes are
     * afterwards is what counts. One that succeeded put the original back: another hand that
     * replaces the file there since (a sync tool carrying another device's bake of the document,
     * seed 4230002) takes it from the document's path as it could at any later time, which leaves the
     * bake nothing to restore.
     */
    private suspend fun moveOriginalBack(
        norm: String,
        aside: String,
        oldSha: String,
        asideHolds: Boolean,
    ) {
        val back = if (asideHolds) runCatchingCancellable { fs.move(aside, norm) } else null
        if (back?.isSuccess == true || fs.holds(norm, oldSha)) return
        throw back?.exceptionOrNull() ?: IllegalStateException("$norm does not read back as its original")
    }

    /**
     * The swap never moved the original: another hand took the file before it could, and nothing of
     * the document's is at the bake's path [norm] to restore. The baked bytes stay a leftover the
     * next bake of the document removes first.
     */
    private fun warnMovedAway(
        norm: String,
        tmpPath: String,
    ) {
        val document = sensitive(norm, DOCUMENT)
        val bakedAt = sensitive(tmpPath, DOCUMENT)
        log.warn("$document was moved away before its bake could swap it; the baked bytes stay at $bakedAt")
    }

    /**
     * Put the original back at [norm] after the swap failed, so the document keeps its hash
     * [oldSha]. The original is at [norm] still (the move aside failed) or under [aside], an
     * ordinary recovery name, so one version is on disk at every step: baked bytes that a failed
     * move still landed at [norm] go back to [tmpPath] before the original moves back, and
     * [tmpPath] goes only once [norm] holds the original again (until then
     * [dev.npn.core.fs.TempFileSweep] keeps it, as it keeps any bake's temporary file whose bytes
     * are not at its document's path). The caller still sees the swap's failure; a restore that
     * fails too is logged with where the original is, which the next rescan indexes; [read] is the
     * original's stat when the bake read it, which proves it under [aside]. One whose
     * swap never got to move the original ([movedAside] false) and finds it at neither place lost
     * nothing: another hand (the app's own path move, a sync tool, the user) took the file, and that
     * hand's rescan indexes it where it went. It can do so at any moment, so also between two looks
     * of this restore (seed 52000014): what counts is where the original is once the restore failed.
     */
    private suspend fun restoreOriginal(
        norm: String,
        oldSha: String,
        bakedSha: String,
        tmpPath: String,
        aside: String,
        movedAside: Boolean,
        read: FileMeta,
    ) {
        // By the stat the original had when the bake read it, which a move keeps, before its hash:
        // a hash that cannot be read just now says nothing of a file only this bake names.
        suspend fun asideHolds() = runCatchingCancellable { holdsWhatWasRead(aside, read, oldSha) }.getOrDefault(false)

        suspend fun normHolds() = runCatchingCancellable { fs.holds(norm, oldSha) }.getOrDefault(false)
        // Still at its path, so the bake never moved it: whatever takes it from here is another hand.
        val neverMoved = !movedAside && normHolds()
        if (!movedAside && !neverMoved && !asideHolds()) {
            warnMovedAway(norm, tmpPath)
            return
        }
        runCatchingCancellable {
            if (!fs.holds(norm, oldSha)) {
                if (fs.exists(norm)) {
                    // A sync writer may have replaced the baked bytes while publication failed.
                    // Its file stays; the original stays under its recovery name.
                    if (!fs.holds(norm, bakedSha)) {
                        throw BakeDisplacedException("$norm holds another file; the original is at $aside")
                    }
                    // A move that reports a failure may still have landed, so where the bytes are
                    // afterwards is what counts.
                    val parked = runCatchingCancellable { fs.move(norm, tmpPath) }
                    if (fs.exists(norm)) {
                        throw IllegalStateException("$norm still holds the baked bytes", parked.exceptionOrNull())
                    }
                }
                moveOriginalBack(norm, aside, oldSha, asideHolds())
            }
        }.onSuccess {
            // The original is back: the baked bytes are a leftover now, which the next bake of the
            // document removes first if this cannot, and so is a copy of the original left aside.
            // Only while it is still there: another hand that replaced it since may have made the
            // baked bytes something else's last copy (a relink of them that landed before the failure).
            log.runLogged("Removing the baked bytes of ${sensitive(norm, DOCUMENT)} after its bake was undone") {
                if (fs.exists(tmpPath) && normHolds()) setAsideLeftover(norm, tmpPath)
            }
            // Apart: baked bytes that cannot be read just now stay, and leave this copy no less extra.
            log.runLogged("Removing the original of ${sensitive(norm, DOCUMENT)} left aside by its undone bake") {
                // The original is back at its name: the one left aside is an extra copy of it.
                gate.reap(aside, oldSha, DeleteAuthority.ExtraCopy(norm))
            }
        }.onFailure { failure ->
            val message = "Restoring ${sensitive(norm, DOCUMENT)} after a failed bake failed"
            // The original under its recovery name, an ordinary one, is indexed by the next rescan:
            // put right, so a warning. Only an original on disk nowhere is an error.
            val kept =
                when {
                    normHolds() -> norm
                    asideHolds() -> aside
                    else -> null
                }
            val baked =
                if (runCatchingCancellable { fs.exists(tmpPath) }.getOrDefault(false)) {
                    ", the baked bytes at ${sensitive(tmpPath, DOCUMENT)}"
                } else {
                    ""
                }
            // The original is kept aside beside the document, so a folder deleted during the bake
            // (by the user, or a sync tool carrying such a delete) takes it as it takes the document:
            // nothing the delete did not ask for.
            val folder = NpnPaths.parentDir(norm)
            val folderGone = folder.isNotEmpty() && runCatchingCancellable { !fs.exists(folder) }.getOrDefault(false)
            when {
                kept != null -> {
                    val keptAt = sensitive(kept, DOCUMENT)
                    log.warn("$message; the original is at $keptAt, where the next rescan finds it$baked", failure)
                }

                // The failed read-back is no fault then, so it is not passed on as one.
                folderGone -> {
                    log.warn(
                        "$message: ${sensitive(folder, FOLDER)} was deleted meanwhile, and the original with it$baked",
                    )
                }

                neverMoved -> {
                    warnMovedAway(norm, tmpPath)
                }

                else -> {
                    log.error("$message; the original is on disk nowhere$baked", failure)
                }
            }
        }
    }
}
