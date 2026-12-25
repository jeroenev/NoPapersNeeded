package dev.npn.core.sync

import dev.npn.core.db.DocumentEntity
import dev.npn.core.fs.KeepStore
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.util.runCatchingCancellable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Names the document behind every remote PDF before anything is planned around it.
 *
 * Identity is SHA-256, so a remote entry is identified by, in order of cost: the manifest (same
 * path, same size and mtime as when it was last identified), the backend's own SHA-256 when the
 * listing carries one, Dropbox's content hash matching a library file of the same size (whose
 * SHA-256, read in the same pass over it, is then the remote file's: [DropboxContentHash]), and
 * finally a download, [TransferLimits.documents] at a time. A downloaded file the library has no row for is kept
 * in staging for the planner's [SyncAction.PublishDocument] to install, so a new document is
 * transferred once; one the library already holds is dropped at once, so identifying a remote full
 * of known documents (a second device's first pass) never fills the disk with copies of them.
 *
 * Trash entries are identified without downloading (but for the case below): by manifest, by backend
 * hash, or by the hash prefix in their name ([NpnPaths.trashHashPrefix]) when exactly one local row
 * of that size has it.
 *
 * A file at a path this device set out to upload to and never saw arrive ([ManifestKind.UPLOAD]) may
 * be the part of the document an upload cut short left there. Unless it holds a document the library
 * knows, it is recorded as nothing until [cutShortUploads] has compared it with that document, so a
 * pass killed in between leaves the next one to do the same.
 */
class DocumentResolver(
    private val fs: LibraryFileSystem,
    private val store: RemoteStore,
    private val staging: LocalStaging,
    private val manifest: SyncManifest,
    installationId: String,
) {
    private val keep = KeepStore(fs, installationId)

    /** Downloaded-but-not-yet-published PDFs, by remote path, for reuse when the plan publishes them. */
    val downloads = LinkedHashMap<String, String>()

    /** A file at a path this device set out to upload [uploaded] to, which holds [docId], no document it knows. */
    private class Undecided(
        val entry: RemoteEntry,
        val kind: ManifestKind,
        val docId: String,
        val uploaded: String,
    )

    private val undecided = ArrayList<Undecided>()

    /** What the files [cutShortUploads] is still to decide on would be, as documents. */
    val undecidedDocIds: List<String> get() = undecided.map { it.docId }

    suspend fun resolve(
        remote: RemoteIndex,
        localRows: List<DocumentEntity>,
        nowMillis: Long,
        report: SyncReportBuilder,
        onProgress: (Int, Int) -> Unit,
    ) {
        val documents = remote.documents.values.toList()
        val known = localRows.mapTo(HashSet()) { it.docId }
        val pending = documents.filter { !manifest[it.path].identifies(it, ManifestKind.DOCUMENT) }
        var done = documents.size - pending.size
        onProgress(done, documents.size)
        val bySize = localRows.groupBy { it.size }
        val hashed = HashMap<String, Pair<String, String>?>()
        val toDownload = ArrayList<RemoteEntry>()
        for (entry in pending) {
            val docId = entry.sha256 ?: entry.dropboxHash?.let { matchLocal(it, bySize[entry.size].orEmpty(), hashed) }
            if (docId == null) {
                toDownload += entry
                continue
            }
            identified(entry, ManifestKind.DOCUMENT, docId, known, nowMillis)
            onProgress(++done, documents.size)
        }
        transferEach(toDownload, store.limits.documents, ::downloadAndHash) { entry, outcome ->
            report.attempt(entry.path) {
                val (scratch, hash) = outcome.getOrThrow()
                if (hash in known) {
                    withContext(NonCancellable) { staging.delete(scratch) }
                } else {
                    downloads[entry.path] = scratch
                }
                identified(entry, ManifestKind.DOCUMENT, hash, known, nowMillis)
            }
            onProgress(++done, documents.size)
        }
        for (entry in remote.trash.values) {
            if (manifest[entry.path].identifies(entry, ManifestKind.TRASH)) continue
            report.attempt(entry.path) { identifyTrash(entry, localRows, known, nowMillis) }
        }
    }

    /**
     * Name the document of a trash entry the manifest does not. A row whose size or mtime moved says
     * nothing about the bytes there now: the old identity is dropped, never inherited. One recorded
     * without an identity is tried again, as the library may hold the document by now: an entry no
     * pass identifies is one the live cleanup never drops (#39).
     */
    private suspend fun identifyTrash(
        entry: RemoteEntry,
        localRows: List<DocumentEntity>,
        known: Set<String>,
        nowMillis: Long,
    ) {
        val recorded = manifest[entry.path]
        val docId =
            entry.sha256
                ?: trashIdentity(entry, localRows)
                // Of no size the document has: only its bytes tell whether it is the start of it.
                ?: if (recorded?.kind == ManifestKind.UPLOAD) hashOf(entry) else null
        if (docId != null) {
            identified(entry, ManifestKind.TRASH, docId, known, nowMillis)
        } else if (!recorded.describes(entry, ManifestKind.TRASH)) {
            record(entry, ManifestKind.TRASH, docId = null, nowMillis)
        }
    }

    /**
     * The files this device's own uploads left cut short, by remote path, each with where the library
     * has the whole document: to be deleted, so that the document goes up whole. That takes three
     * things: this device set out to upload the document to that very path, the document's file is
     * here (in the library, its trash or its keep store), and the remote file is its start
     * ([startsWithPart]). Every other file is recorded as what it holds, a document like any other the
     * library lacks; one whose comparison failed, or whose document's file moved meanwhile, waits
     * for the next pass.
     */
    suspend fun cutShortUploads(
        documents: List<LocalDocument>,
        nowMillis: Long,
        report: SyncReportBuilder,
    ): Map<String, SyncAction.Replacement.Here> {
        val cutShort = LinkedHashMap<String, SyncAction.Replacement.Here>()
        for (file in undecided) {
            report.attempt(file.entry.path) {
                // Under the remote's name too: an upload to a new name gives the library file that name
                // first, which its row follows only at the next rescan. The keep store last: a bake or
                // a trash copies a document there before its file goes.
                val row = documents.firstOrNull { it.docId == file.uploaded }
                val here =
                    listOfNotNull(row?.relPath?.takeIf { row.fileAtRelPath }, file.entry.path, row?.trashEntry)
                        .distinct()
                        .firstOrNull { fs.exists(it) && fs.startsWithPart(it, file.uploaded, file.entry, file.docId) }
                        ?: keep
                            .entry(file.uploaded)
                            ?.path
                            ?.takeIf { fs.startsWithPart(it, file.uploaded, file.entry, file.docId) }
                when {
                    here != null -> {
                        cutShort[file.entry.path] = SyncAction.Replacement.Here(file.uploaded, here)
                    }

                    // Moved since [documents] was read (a rename, a trash): the next pass reads where to.
                    row?.fileAtRelPath == true && !fs.exists(row.relPath) -> {}

                    else -> {
                        record(file.entry, file.kind, file.docId, nowMillis)
                    }
                }
            }
        }
        return cutShort
    }

    /** [entry] holds [docId]: recorded, unless it may be what an upload of this device's left ([undecided]). */
    private suspend fun identified(
        entry: RemoteEntry,
        kind: ManifestKind,
        docId: String,
        known: Set<String>,
        nowMillis: Long,
    ) {
        val upload = manifest[entry.path]?.takeIf { it.kind == ManifestKind.UPLOAD }?.docId
        if (upload == null || docId in known) {
            record(entry, kind, docId, nowMillis)
        } else {
            undecided += Undecided(entry, kind, docId, upload)
        }
    }

    /**
     * A manifest row still names the document behind [entry]: same kind, an identity, unchanged
     * size/mtime, and no hash in the listing that says otherwise.
     */
    private fun ManifestEntry?.identifies(
        entry: RemoteEntry,
        kind: ManifestKind,
    ): Boolean = this?.docId != null && describes(entry, kind)

    /**
     * A manifest row is still about the file [entry]: same kind, unchanged size/mtime, and, when the
     * listing reports the file's SHA-256, of the document the row names. A row an earlier build
     * recorded for a file another device's upload had just replaced names the wrong document for as
     * long as that file keeps its size and mtime.
     */
    private fun ManifestEntry?.describes(
        entry: RemoteEntry,
        kind: ManifestKind,
    ): Boolean = this != null && this.kind == kind && matches(entry) && (entry.sha256 == null || entry.sha256 == docId)

    private suspend fun record(
        entry: RemoteEntry,
        kind: ManifestKind,
        docId: String?,
        nowMillis: Long,
    ) = manifest.record(ManifestEntry(entry.path, kind, entry.size, entry.mtimeMillis, docId), nowMillis)

    /**
     * The SHA-256 of the library file among [candidates] (rows of the remote file's size) whose
     * Dropbox content hash is [dropboxHash], or null when none has it. Each file is read once a
     * pass ([hashed]); one that cannot be read is no match, and the remote file is downloaded.
     */
    private suspend fun matchLocal(
        dropboxHash: String,
        candidates: List<DocumentEntity>,
        hashed: MutableMap<String, Pair<String, String>?>,
    ): String? {
        for (row in candidates) {
            val hashes =
                hashed.getOrPut(row.relPath) {
                    runCatchingCancellable { fs.sha256AndDropboxHash(row.relPath) }.getOrNull()
                }
            if (hashes?.second == dropboxHash) return hashes.first
        }
        return null
    }

    /** Download [entry] to a scratch file and hash it: the scratch path and the file's SHA-256. */
    private suspend fun downloadAndHash(entry: RemoteEntry): Pair<String, String> {
        val scratch = staging.newPath(".pdf")
        var fetched = false
        try {
            store.download(entry.path, scratch)
            val size = staging.size(scratch)
            if (size != entry.size) {
                throw RemoteRaceException("Downloaded ${size ?: "unknown"} bytes, listing said ${entry.size}")
            }
            val hash = staging.sha256(scratch)
            fetched = true
            return scratch to hash
        } finally {
            if (!fetched) withContext(NonCancellable) { staging.delete(scratch) }
        }
    }

    /** The SHA-256 of [entry]'s bytes, downloaded for that alone. */
    private suspend fun hashOf(entry: RemoteEntry): String {
        val (scratch, hash) = downloadAndHash(entry)
        withContext(NonCancellable) { staging.delete(scratch) }
        return hash
    }

    private fun trashIdentity(
        entry: RemoteEntry,
        localRows: List<DocumentEntity>,
    ): String? {
        val marker = NpnPaths.trashHashPrefix(NpnPaths.fileName(entry.path)) ?: return null
        return localRows
            .singleOrNull { it.docId.startsWith(marker) && it.size == entry.size }
            ?.docId
            ?.takeIf { it.length == NpnPaths.SHA256_HEX_LENGTH }
    }

    /** Drop every download the plan did not consume. */
    suspend fun cleanup() {
        for (scratch in downloads.values) runCatchingCancellable { staging.delete(scratch) }
        downloads.clear()
    }
}
