package dev.npn.core.sync

import dev.npn.core.fs.DeleteAuthority
import dev.npn.core.fs.DeleteGate
import dev.npn.core.fs.DocumentFacts
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.TrashOps
import dev.npn.core.fs.hasStoredStat
import dev.npn.core.fs.uniquifyByHash
import dev.npn.core.util.IdSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Executes the local half of a plan: installs downloaded documents and mirrors the journal's
 * trash/delete decisions onto this replica's files, as a folder syncer would deliver another
 * device's moves; the rescan that follows projects them. Every step re-verifies the file's SHA-256
 * against the document it is supposed to be before moving or removing it, so a file that took the
 * same name meanwhile is left alone and reported rather than acted on. Each trash, restore and
 * delete is decided again under the journal's writer lock ([SyncHooks.serialized]), so a restore or
 * an import the user makes after the pass planned is not undone by it.
 */
class LocalApplier(
    private val fs: LibraryFileSystem,
    private val staging: LocalStaging,
    private val store: RemoteStore,
    private val downloads: MutableMap<String, String>,
    private val hooks: SyncHooks,
    private val manifest: SyncManifest,
    private val nowMillis: Long,
    private val ids: IdSource,
) {
    private val trashOps = TrashOps(fs)

    /** The one way cloud sync takes a document's bytes from the library: a deleted or superseded document's. */
    private val gate = DeleteGate(fs)

    /** Returns how many actions changed the library folder. */
    suspend fun apply(
        actions: List<SyncAction.Local>,
        report: SyncReportBuilder,
        onProgress: (Int, Int) -> Unit,
    ): Int {
        var changed = 0
        for ((index, action) in actions.withIndex()) {
            onProgress(index, actions.size)
            val path = pathOf(action)
            report.attempt(path) {
                if (applyOne(action, report)) {
                    changed++
                    report.appliedLocally++
                }
                // Installed, or found in place already: either way nothing is owed for it.
                if (action is SyncAction.PublishDocument ||
                    action is SyncAction.DownloadTrash
                ) {
                    report.settledDownloads++
                }
            }
        }
        return changed
    }

    private fun pathOf(action: SyncAction.Local): String =
        when (action) {
            is SyncAction.PublishDocument -> action.remotePath
            is SyncAction.RestoreLocalTrash -> action.trashEntry
            is SyncAction.MoveLocalToTrash -> action.relPath
            is SyncAction.MoveLocal -> action.from
            is SyncAction.RecordLocalPath -> action.localPath
            is SyncAction.DeleteLocalFile -> action.relPath
            is SyncAction.DownloadTrash -> action.entry.path
        }

    private suspend fun applyOne(
        action: SyncAction.Local,
        report: SyncReportBuilder,
    ): Boolean =
        when (action) {
            is SyncAction.PublishDocument -> {
                publish(action, report)
            }

            is SyncAction.RestoreLocalTrash -> {
                restore(action, report)
            }

            is SyncAction.MoveLocalToTrash -> {
                moveToTrash(action, report)
            }

            is SyncAction.MoveLocal -> {
                moveLocal(action, report)
            }

            is SyncAction.RecordLocalPath -> {
                manifest.recordLocalPath(action.remotePath, action.localPath, nowMillis)
                false
            }

            is SyncAction.DeleteLocalFile -> {
                deleteFile(action, report)
            }

            is SyncAction.DownloadTrash -> {
                val downloaded = downloadTrash(action)
                if (downloaded) report.downloadedTrash++
                downloaded
            }
        }

    private suspend fun publish(
        action: SyncAction.PublishDocument,
        report: SyncReportBuilder,
    ): Boolean {
        if (fs.exists(action.targetRelPath) && fs.sha256(action.targetRelPath) == action.docId) return false
        val scratch = downloads.remove(action.remotePath) ?: staging.newPath(".pdf")
        try {
            if (!staging.exists(scratch)) store.download(action.remotePath, scratch)
            if (staging.sha256(scratch) != action.docId) {
                throw RemoteRaceException("Remote document changed while syncing: ${action.remotePath}")
            }
            if (fs.exists(action.targetRelPath)) removeSupersededAt(action.targetRelPath, action.docId)
            val target = uniquifyByHash(action.targetRelPath, action.docId, exists = fs::exists)
            if (target != action.targetRelPath) {
                report.conflicts +=
                    SyncConflict(action.docId, action.remotePath, ConflictKind.INSTALLED_AS_COPY, otherPath = target)
            }
            fs.importExternal(staging.externalSource(scratch), target)
            if (fs.sha256(target) != action.docId) throw RemoteRaceException("Installed file changed at once: $target")
            manifest.recordLocalPath(action.remotePath, target, nowMillis)
            report.downloadedDocuments++
            return true
        } finally {
            withContext(NonCancellable) { staging.delete(scratch) }
        }
    }

    /**
     * The file at [relPath], where a document's successor is to be installed, may hold bytes a relink
     * superseded (the original of a bake another device made): those are the successor's old
     * version, which the bake removed there, so they make way here too rather than push the
     * successor to a uniquified name. Anything else at [relPath] stays.
     */
    private suspend fun removeSupersededAt(
        relPath: String,
        successor: String,
    ) {
        hooks.serialized { journal ->
            val checked = fs.stat(relPath) ?: return@serialized
            val held = fs.sha256(relPath)
            if (held != successor && journal.successorOf(held) == successor) {
                gate.reapClaimed(relPath, asideOf(relPath), held, DeleteAuthority.Superseded(journal.facts()), checked)
            }
        }
    }

    private suspend fun restore(
        action: SyncAction.RestoreLocalTrash,
        report: SyncReportBuilder,
    ): Boolean =
        hooks.serialized { journal ->
            if (!journal.isCurrent(action.docId) || !verified(action.trashEntry, action.docId, report)) {
                return@serialized false
            }
            fs.move(action.trashEntry, trashOps.restoreTarget(action.targetRelPath, action.docId, fs::exists))
            true
        }

    /**
     * Give the document's library file the remote's name: only while the library shows it, the file
     * still holds it, and the new name is free here; anything else waits for the next pass.
     */
    private suspend fun moveLocal(
        action: SyncAction.MoveLocal,
        report: SyncReportBuilder,
    ): Boolean {
        val moved =
            hooks.serialized { journal ->
                if (!journal.isCurrent(action.docId) || !verified(action.from, action.docId, report)) {
                    return@serialized false
                }
                if (fs.exists(action.to)) {
                    report.conflicts += SyncConflict(action.docId, action.to, ConflictKind.TARGET_OCCUPIED)
                    return@serialized false
                }
                fs.move(action.from, action.to)
                true
            }
        if (moved) manifest.recordLocalPath(action.remotePath, action.to, nowMillis)
        return moved
    }

    /**
     * Move the document's file into the trash, as the device that trashed it did. The check of the
     * file and the move are two steps another process can come between (an overwrite by rename), so
     * the file the move took is checked again where it went, by the stat the check saw, which a move
     * keeps, or else by its hash. Another file goes back to the path, or beside it when that was
     * taken again: left in the trash under the document's name, it would be hidden for good, as no
     * rescan indexes the trash and no restore or purge takes it.
     */
    private suspend fun moveToTrash(
        action: SyncAction.MoveLocalToTrash,
        report: SyncReportBuilder,
    ): Boolean =
        hooks.serialized { journal ->
            val checked = fs.stat(action.relPath)
            if (!journal.isTrashed(action.docId) || checked == null ||
                !verified(action.relPath, action.docId, report)
            ) {
                return@serialized false
            }
            val target =
                action.remoteTrashPath?.takeUnless { fs.exists(it) }
                    ?: trashOps.trashTarget(action.relPath, action.docId, action.episodeMillis)
            fs.move(action.relPath, target)
            val moved = fs.stat(target)
            if (moved != null && moved.hasStoredStat(checked.size, checked.mtimeMillis)) return@serialized true
            val held = fs.sha256(target)
            if (held == action.docId) return@serialized true
            report.conflicts += SyncConflict(action.docId, action.relPath, ConflictKind.LOCAL_CHANGED)
            val back = uniquifyByHash(action.relPath, held, exists = fs::exists)
            fs.move(target, back)
            back != action.relPath
        }

    /**
     * Delete a copy of a deleted document, only while the journal still has it deleted and the file
     * still holds its bytes: an import that brought the bytes back since the pass planned keeps them.
     * One at the document's path is claimed first ([DeleteGate.reapClaimed]). A trash entry is
     * deleted where it lies: under a recovery name in the trash it would be no document's entry, and
     * nothing would take it if its delete or its way back were cut short.
     */
    private suspend fun deleteFile(
        action: SyncAction.DeleteLocalFile,
        report: SyncReportBuilder,
    ): Boolean =
        hooks.serialized { journal ->
            val checked = fs.stat(action.relPath)
            if (!journal.isDeleted(action.docId) || !verified(action.relPath, action.docId, report)) {
                return@serialized false
            }
            val authority = DeleteAuthority.Tombstone(journal.facts())
            if (action.relPath.startsWith(NpnPaths.TRASH_DIR + "/")) {
                gate.reap(action.relPath, action.docId, authority, checked)
            } else {
                gate.reapClaimed(action.relPath, asideOf(action.relPath), action.docId, authority, checked)
            }
        }

    /**
     * A recovery name beside [relPath], to claim the file there under before it is deleted
     * ([DeleteGate.reapClaimed]): another sync tool writing the folder too can rename another file
     * over it between the check and the delete.
     */
    private fun asideOf(relPath: String): String = NpnPaths.Temp.recoveryPath(beside = relPath, nonce = ids.next())

    /**
     * Bring a trash entry here, unless it holds other bytes than the document its name stands for:
     * the part of it another device's upload has sent so far, or was cut short at. Taken in, it would
     * pass for that document's file in this trash, and the whole one, once up, would find its name taken.
     */
    private suspend fun downloadTrash(action: SyncAction.DownloadTrash): Boolean {
        val path = action.entry.path
        if (fs.exists(path)) return false
        val scratch = staging.newPath(".pdf")
        try {
            store.download(path, scratch)
            val size = staging.size(scratch)
            if (size != action.entry.size) {
                throw RemoteRaceException("Downloaded ${size ?: "unknown"} bytes, listing said ${action.entry.size}")
            }
            val marker = NpnPaths.trashHashPrefix(NpnPaths.fileName(path))
            if (marker != null && !staging.sha256(scratch).startsWith(marker)) {
                throw RemoteRaceException("Downloaded trash entry does not hold the document its name has: $path")
            }
            if (fs.exists(path)) return false
            fs.importExternal(staging.externalSource(scratch), path)
            return true
        } finally {
            withContext(NonCancellable) { staging.delete(scratch) }
        }
    }

    /** The file at [relPath] still is [docId]; anything else is reported and left untouched. */
    private suspend fun verified(
        relPath: String,
        docId: String,
        report: SyncReportBuilder,
    ): Boolean {
        if (!fs.exists(relPath)) return false
        if (fs.sha256(relPath) == docId) return true
        report.conflicts += SyncConflict(docId, relPath, ConflictKind.LOCAL_CHANGED)
        return false
    }
}

/** What [this] journal says of a document, for the [DeleteGate]. */
private fun SyncJournal.facts(): DocumentFacts {
    val journal = this
    return object : DocumentFacts {
        override suspend fun isDeleted(docId: String): Boolean = journal.isDeleted(docId)

        override suspend fun isTrashed(docId: String): Boolean = journal.isTrashed(docId)

        override suspend fun successorOf(docId: String): String = journal.successorOf(docId)
    }
}
