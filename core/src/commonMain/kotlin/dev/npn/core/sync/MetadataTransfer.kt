package dev.npn.core.sync

import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.publishStagedOnce
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.journal.JournalPaths
import dev.npn.core.util.IdSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Moves the write-once metadata set between the library and the remote. Downloads are verified
 * before anything reaches a library path: a content-addressed object must hash to the name it
 * claims and is then published through [LibraryFileSystem.publishVerifiedObjectOnce]; a write-once
 * internal must match its listed size and is installed with a create-only import. Uploads are
 * written out to staging first so the transport only ever reads plain files. Transfers run several
 * at once ([transferEach]); verifying, publishing and the report take one file at a time.
 */
class MetadataTransfer(
    private val fs: LibraryFileSystem,
    private val staging: LocalStaging,
    private val store: RemoteStore,
    private val installationId: String,
    private val ids: IdSource,
) {
    /**
     * Returns how many files were published locally. Downloads run [TransferLimits.metadataDownloads] at
     * a time; each is verified and published on its own, one after another.
     */
    suspend fun pull(
        entries: List<RemoteEntry>,
        report: SyncReportBuilder,
        onProgress: (Int, Int) -> Unit,
    ): Int {
        var published = 0
        var done = 0
        onProgress(0, entries.size)
        transferEach(entries, store.limits.metadataDownloads, ::fetch) { entry, fetched ->
            report.attempt(entry.path) {
                if (publish(entry, fetched.getOrThrow())) {
                    published++
                    report.downloadedObjects++
                }
            }
            onProgress(++done, entries.size)
        }
        return published
    }

    /** Uploads run [TransferLimits.metadataUploads] at a time. */
    suspend fun push(
        relPaths: List<String>,
        report: SyncReportBuilder,
        onProgress: (Int, Int) -> Unit,
    ) {
        var done = 0
        onProgress(0, relPaths.size)
        transferEach(relPaths, store.limits.metadataUploads, ::upload) { relPath, uploaded ->
            report.attempt(relPath) {
                uploaded.getOrThrow()
                report.uploadedObjects++
                report.settledUploads++
            }
            onProgress(++done, relPaths.size)
        }
    }

    /** Download [entry]'s file to a scratch file, or null when the library has it already. */
    private suspend fun fetch(entry: RemoteEntry): String? {
        if (fs.exists(entry.path)) return null
        val scratch = staging.newPath(".part")
        var fetched = false
        try {
            store.download(entry.path, scratch)
            fetched = true
            return scratch
        } finally {
            if (!fetched) withContext(NonCancellable) { staging.delete(scratch) }
        }
    }

    /**
     * True when the file was newly published; false when it turned out to be present already. A
     * journal object or snapshot is verified against the hash its name claims; a write-once internal,
     * which names none, against its listed size.
     */
    private suspend fun publish(
        entry: RemoteEntry,
        scratch: String?,
    ): Boolean {
        if (scratch == null) return false
        val path = entry.path
        try {
            if (fs.exists(path)) return false
            val journalObject = SyncPaths.classify(path) as? SyncPathClass.JournalObject
            return if (journalObject != null) {
                publishObject(path, scratch, journalObject)
            } else {
                publishWriteOnce(entry, scratch)
            }
        } finally {
            withContext(NonCancellable) { staging.delete(scratch) }
        }
    }

    private suspend fun publishObject(
        canonical: String,
        scratch: String,
        journalObject: SyncPathClass.JournalObject,
    ): Boolean {
        val hash = journalObject.hash
        if (staging.sha256(scratch) != hash) {
            throw RemoteRaceException("Downloaded object does not hash to its name: $canonical")
        }
        val stagingRel = JournalPaths.stagingPath(hash, installationId, ids.next(), journalObject.snapshot)
        // The same object may arrive by another route meanwhile (a folder syncer beside the cloud):
        // a target that then holds its bytes is published all the same.
        fs.publishStagedOnce(stagingRel, canonical, hash, targetHeldCounts = true) {
            fs.importExternal(staging.externalSource(scratch), stagingRel)
        }
        return true
    }

    private suspend fun publishWriteOnce(
        entry: RemoteEntry,
        scratch: String,
    ): Boolean {
        val size = staging.size(scratch)
        if (size != entry.size) {
            throw RemoteRaceException("Downloaded file size ${size ?: "unknown"} differs from listing ${entry.size}")
        }
        // Two devices never write the same sidecar or segment name (the writer id is in the name),
        // so a target that appeared meanwhile is this same file arriving by another route.
        if (fs.exists(entry.path)) return false
        fs.importExternal(staging.externalSource(scratch), entry.path)
        return true
    }

    private suspend fun upload(relPath: String) {
        val bytes = fs.readBytes(relPath)
        val expectedHash = (SyncPaths.classify(relPath) as? SyncPathClass.JournalObject)?.hash
        if (expectedHash != null) {
            check(sha256Bytes(bytes) == expectedHash) { "Local object does not hash to its name: $relPath" }
        }
        val scratch = staging.newPath(".part")
        try {
            staging.write(scratch, bytes)
            store.upload(scratch, relPath)
        } finally {
            withContext(NonCancellable) { staging.delete(scratch) }
        }
    }
}
