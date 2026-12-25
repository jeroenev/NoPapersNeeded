package dev.npn.core.sync

import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.holds
import dev.npn.core.sync.SyncAction.Replacement
import dev.npn.core.util.runCatchingCancellable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Executes the remote half of a plan. Every move and delete is guarded twice: the entry must still
 * be exactly what the listing showed (size and mtime), and a move's destination must still be
 * free — checked with a fresh `stat` right before the call, which closes most of the window between
 * planning and acting. A guard that fails is a conflict, not an error: the remote changed under us
 * and the next pass will plan against what is there now. Uploads run several at once
 * ([transferEach]); the manifest and the report take each one's outcome in turn.
 */
class RemotePusher(
    private val fs: LibraryFileSystem,
    private val staging: LocalStaging,
    private val store: RemoteStore,
    private val manifest: SyncManifest,
    private val nowMillis: Long,
) {
    suspend fun push(
        actions: List<SyncAction.Remote>,
        report: SyncReportBuilder,
        onProgress: (Int, Int) -> Unit,
    ) {
        var done = 0
        onProgress(0, actions.size)
        // Uploads take no name another action frees or takes, so a run of them goes
        // [TransferLimits.documents] at a time; moves and deletes keep the plan's order around them.
        for (run in runs(actions)) {
            if (run.first().isUpload) {
                manifest.recordUploads(uploadsOf(run), nowMillis)
                transferEach(run, store.limits.documents, ::upload) { action, outcome ->
                    report.attempt(pathOf(action)) { settle(action, outcome.getOrThrow(), report) }
                    onProgress(++done, actions.size)
                }
            } else {
                val action = run.single()
                report.attempt(pathOf(action)) { pushOne(action, report) }
                onProgress(++done, actions.size)
            }
        }
    }

    private val SyncAction.Remote.isUpload: Boolean
        get() = this is SyncAction.UploadDocument || this is SyncAction.UploadTrash

    /** The documents [run] uploads, by the remote path each goes to; a trash entry no row owns, by its hash. */
    private suspend fun uploadsOf(run: List<SyncAction.Remote>): Map<String, String> =
        buildMap {
            for (action in run) {
                if (action is SyncAction.UploadDocument) put(action.remotePath, action.docId)
                if (action is SyncAction.UploadTrash) {
                    val docId = action.docId ?: runCatchingCancellable { fs.sha256(action.relPath) }.getOrNull()
                    if (docId != null) put(action.relPath, docId)
                }
            }
        }

    /** [actions] in order, each run of consecutive uploads together and every other action alone. */
    private fun runs(actions: List<SyncAction.Remote>): List<List<SyncAction.Remote>> {
        val runs = ArrayList<MutableList<SyncAction.Remote>>()
        for (action in actions) {
            val last = runs.lastOrNull()
            if (action.isUpload && last != null &&
                last.first().isUpload
            ) {
                last += action
            } else {
                runs += mutableListOf(action)
            }
        }
        return runs
    }

    private fun pathOf(action: SyncAction.Remote): String =
        when (action) {
            is SyncAction.UploadDocument -> action.relPath
            is SyncAction.MoveRemote -> action.from
            is SyncAction.DeleteRemote -> action.path
            is SyncAction.UploadTrash -> action.relPath
        }

    private suspend fun pushOne(
        action: SyncAction.Remote,
        report: SyncReportBuilder,
    ) {
        when (action) {
            is SyncAction.MoveRemote -> move(action, report)
            is SyncAction.DeleteRemote -> delete(action, report)
            is SyncAction.UploadDocument, is SyncAction.UploadTrash -> error("uploads go through transferEach")
        }
    }

    /** What an upload came to: the transfer touches nothing shared, its [settle] records it. */
    private sealed interface Uploaded {
        /**
         * Another file is at the remote name: the remote changed since the listing, before the upload or
         * right after it.
         */
        data object Occupied : Uploaded

        /** The library file no longer holds the document. */
        data object LocalChanged : Uploaded

        /** Up, read from [source]; [entry] is the remote's own view of it, to guard by. */
        data class Done(
            val entry: RemoteEntry,
            val source: String,
        ) : Uploaded
    }

    private suspend fun upload(action: SyncAction.Remote): Uploaded =
        when (action) {
            is SyncAction.UploadDocument -> uploadDocument(action)
            is SyncAction.UploadTrash -> uploadTrash(action)
            is SyncAction.MoveRemote, is SyncAction.DeleteRemote -> error("only uploads are transferred")
        }

    private suspend fun uploadDocument(action: SyncAction.UploadDocument): Uploaded {
        if (store.stat(action.remotePath) != null) return Uploaded.Occupied
        // Planned under a new name: the move may have found the name taken this pass, by a file that
        // is not this document. Read whichever name holds it (rare, so the hash is affordable).
        val source =
            action.formerRelPath
                ?.takeIf { !fs.holds(action.relPath, action.docId) && fs.holds(it, action.docId) }
                ?: action.relPath
        return uploadVerified(source, action.remotePath, action.docId)
    }

    private suspend fun uploadTrash(action: SyncAction.UploadTrash): Uploaded {
        if (store.stat(action.relPath) != null) return Uploaded.Occupied
        return uploadVerified(action.relPath, action.relPath, action.docId)
    }

    private suspend fun settle(
        action: SyncAction.Remote,
        uploaded: Uploaded,
        report: SyncReportBuilder,
    ) {
        when (action) {
            is SyncAction.UploadDocument -> {
                when (uploaded) {
                    Uploaded.Occupied -> {
                        report.conflicts += SyncConflict(action.docId, action.remotePath, ConflictKind.REMOTE_CHANGED)
                    }

                    Uploaded.LocalChanged -> {
                        report.conflicts += SyncConflict(action.docId, action.remotePath, ConflictKind.LOCAL_CHANGED)
                    }

                    is Uploaded.Done -> {
                        manifest.record(
                            ManifestEntry(
                                action.remotePath,
                                ManifestKind.DOCUMENT,
                                uploaded.entry.size,
                                uploaded.entry.mtimeMillis,
                                action.docId,
                                localPath = uploaded.source,
                            ),
                            nowMillis,
                        )
                        report.uploadedDocuments++
                        report.settledUploads++
                    }
                }
            }

            is SyncAction.UploadTrash -> {
                when (uploaded) {
                    // Another device put the entry up first, which is all the trash needs; or a file landed on
                    // its name since, which the next pass identifies.
                    Uploaded.Occupied -> {
                        report.settledUploads++
                    }

                    Uploaded.LocalChanged -> {
                        action.docId?.let {
                            report.conflicts += SyncConflict(it, action.relPath, ConflictKind.LOCAL_CHANGED)
                        }
                    }

                    is Uploaded.Done -> {
                        manifest.record(
                            ManifestEntry(
                                action.relPath,
                                ManifestKind.TRASH,
                                uploaded.entry.size,
                                uploaded.entry.mtimeMillis,
                                action.docId,
                            ),
                            nowMillis,
                        )
                        report.uploadedObjects++
                        report.settledUploads++
                    }
                }
            }

            is SyncAction.MoveRemote, is SyncAction.DeleteRemote -> {
                error("only uploads are settled")
            }
        }
    }

    /**
     * Copy the library file out to staging chunk by chunk (a large scan never sits in memory whole),
     * confirm the copy still is [docId] when one is expected, and upload it. Done carries the remote's
     * own view of the uploaded file (the size/mtime to guard by); LocalChanged means the local file no
     * longer holds the document. A remote file smaller than the copy is taken for the upload cut short
     * on a backend that writes in place: it is removed, never left for another replica to take for a new
     * document. A larger one cannot be the copy: another device's upload or move landed on the name
     * since (rclone's copy and move replace), so it stays for the next pass to identify.
     */
    private suspend fun uploadVerified(
        relPath: String,
        remotePath: String,
        docId: String?,
    ): Uploaded {
        val scratch = staging.newPath(".pdf")
        try {
            staging.writeStreaming(scratch) { sink -> fs.readChunked(relPath, sink) }
            if (docId != null && staging.sha256(scratch) != docId) return Uploaded.LocalChanged
            val size = checkNotNull(staging.size(scratch)) { "Staged copy gone before its upload: $scratch" }
            uploadRemovingCutShort(scratch, remotePath, size)
            val uploaded =
                store.stat(remotePath) ?: throw RemoteRaceException("Uploaded file not found on remote: $remotePath")
            if (uploaded.size > size) return Uploaded.Occupied
            if (uploaded.size < size) {
                store.delete(remotePath)
                throw RemoteRaceException("Upload cut short: $remotePath has ${uploaded.size} of $size bytes")
            }
            return Uploaded.Done(uploaded, relPath)
        } finally {
            withContext(NonCancellable) { staging.delete(scratch) }
        }
    }

    /**
     * Upload [scratch] to [remotePath]. An upload that fails on a backend that writes in place may
     * have left part of the copy there, which the next pass would otherwise identify as a new
     * document: a file there smaller than the copy's [size] is taken for it and removed, as
     * [uploadVerified] removes one after an upload that returned; nothing else is touched. The
     * upload's failure is rethrown, carrying what failed in that cleanup, if anything did. Where the
     * cleanup fails too, or the app is killed first, the next pass removes the part
     * ([DocumentResolver.cutShortUploads]).
     */
    private suspend fun uploadRemovingCutShort(
        scratch: String,
        remotePath: String,
        size: Long,
    ) {
        runCatchingCancellable { store.upload(scratch, remotePath) }.onFailure { failed ->
            runCatchingCancellable {
                val left = store.stat(remotePath)
                if (left != null && left.size < size) store.delete(remotePath)
            }.onFailure(failed::addSuppressed)
            throw failed
        }
    }

    private suspend fun move(
        action: SyncAction.MoveRemote,
        report: SyncReportBuilder,
    ) {
        if (!stillExpected(action.from, action.expected)) {
            report.conflicts += SyncConflict(action.docId, action.from, ConflictKind.REMOTE_CHANGED)
            return
        }
        // A case-only rename on a backend that folds case finds the file itself at the destination;
        // rclone renames it in place.
        if (!action.from.equals(action.to, ignoreCase = true) && store.stat(action.to) != null) {
            report.conflicts += SyncConflict(action.docId, action.to, ConflictKind.TARGET_OCCUPIED)
            return
        }
        store.move(action.from, action.to)
        val moved = store.stat(action.to) ?: throw RemoteRaceException("Moved file not found on remote: ${action.to}")
        manifest.remove(action.from)
        if (!moved.mayBe(action.expected, action.docId)) {
            // Another device's upload or move landed on the destination since the check that it was
            // free: the file there now is not the one moved, and recorded as it, every later pass
            // would trust the name for as long as that file keeps its size and mtime.
            report.conflicts += SyncConflict(action.docId, action.to, ConflictKind.REMOTE_CHANGED)
            return
        }
        val kind =
            if (SyncPaths.classify(action.to) ==
                SyncPathClass.Trash
            ) {
                ManifestKind.TRASH
            } else {
                ManifestKind.DOCUMENT
            }
        manifest.record(
            ManifestEntry(action.to, kind, moved.size, moved.mtimeMillis, action.docId, action.localPath),
            nowMillis,
        )
        report.movedRemote++
    }

    /** The library's copy first: a large scan takes a while to hash, and the remote file is to be looked at last. */
    private suspend fun delete(
        action: SyncAction.DeleteRemote,
        report: SyncReportBuilder,
    ) {
        val copy = action.replacedBy
        val lost =
            when {
                copy is Replacement.Here && !fs.holds(copy.relPath, copy.docId) -> ConflictKind.LOCAL_CHANGED

                !stillExpected(action.path, action.expected) -> ConflictKind.REMOTE_CHANGED

                copy is Replacement.OnRemote &&
                    !stillExpected(
                        copy.entry.path,
                        copy.entry,
                    )
                -> ConflictKind.REMOTE_CHANGED

                else -> null
            }
        if (lost != null) {
            report.conflicts += SyncConflict(action.docId, action.path, lost)
            return
        }
        store.delete(action.path)
        manifest.remove(action.path)
        report.deletedRemote++
    }

    /**
     * Whether this, the remote's view of a file a move just put in place, may still be the file the
     * move took ([expected], the document [docId]): of its size, and of its content hashes where the
     * remote reports them. Without a hash (rclone is asked for SHA-256 and Dropbox's only, so
     * OneDrive, Box, S3 and WebDAV report neither), a file of the same size is taken for it: the
     * mtime would tell more, but a backend whose server-side move sets it would fail every move.
     */
    private fun RemoteEntry.mayBe(
        expected: RemoteEntry,
        docId: String?,
    ): Boolean {
        val sha = expected.sha256 ?: docId
        return size == expected.size &&
            (sha256 == null || sha == null || sha256 == sha) &&
            (dropboxHash == null || expected.dropboxHash == null || dropboxHash == expected.dropboxHash)
    }

    private suspend fun stillExpected(
        path: String,
        expected: RemoteEntry,
    ): Boolean {
        val current = store.stat(path) ?: return false
        return current.mtimeMillis == expected.mtimeMillis && current.mayBe(expected, docId = null)
    }
}
