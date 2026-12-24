package dev.npn.core.sim

import dev.npn.core.db.DeviceDatabase
import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.journal.JournalFolder
import dev.npn.core.journal.JournalPath
import dev.npn.core.journal.JournalPaths
import dev.npn.core.sync.DropboxContentHash
import dev.npn.core.sync.RemoteEntry
import dev.npn.core.sync.RemoteStore
import dev.npn.core.sync.SyncTransport
import dev.npn.core.sync.TransportAvailability
import dev.npn.core.util.EpochClock
import kotlinx.coroutines.delay
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.util.TreeMap
import kotlin.random.Random

/**
 * How a seed's cloud remote behaves, when the seed syncs its replicas through one ([SyncConfig.cloud])
 * instead of a folder sync tool: whether paths fold case (OneDrive, Dropbox, Box, SMB), whether the
 * listing reports SHA-256 (rclone's local and sftp backends, Google Drive and pCloud do) or Dropbox's
 * content hash (which names a PDF the library holds; any other is identified by a download), and
 * how often a call fails. A pass makes several calls at once.
 */
data class CloudOptions(
    val caseInsensitive: Boolean,
    val reportsHashes: Boolean,
    /** Percent of remote calls that fail before taking effect, while faults are on. */
    val failPercent: Int,
    /** Whether the listing reports Dropbox's content hash, which names a document the library holds. */
    val reportsDropboxHash: Boolean = false,
)

/**
 * The cloud remote every replica's session syncs through: one [RemoteStore] in memory, behind the
 * real sync engine ([dev.npn.core.sync.SyncEngine]) each session runs, as rclone is behind it in
 * production. Each call waits a seeded stretch of virtual time, so passes of several replicas and
 * their sessions' own work interleave, and fails now and then while [faultsOn]. Uploads take the
 * virtual clock's time as their mtime; a move keeps it, as the consumer clouds do. With
 * [CloudOptions.caseInsensitive] a path names whatever file its case-folded form does, and a write
 * to it replaces that file under its existing name.
 */
internal class SimRemote(
    private val clock: EpochClock,
    private val random: Random,
    val options: CloudOptions,
) : SyncTransport,
    RemoteStore {
    private class Stored(
        val bytes: ByteArray,
        val mtime: Long,
    )

    private val files = TreeMap<String, Stored>()

    /** Off while the simulation brings everything to rest: a full sync must be able to converge. */
    var faultsOn = true

    /** The replicas' folders, where a document deleted here may still have a copy ([violations]). */
    var folders: List<InMemoryLibraryFileSystem> = emptyList()

    /** Each delete here of the last copy of a document linked to one whose bytes are nowhere either. */
    val violations = ArrayList<String>()

    override suspend fun availability(): TransportAvailability = TransportAvailability.Available("sim")

    override fun open(remote: String): RemoteStore = this

    override suspend fun list(): List<RemoteEntry> {
        call("list")
        return files.map { (path, stored) -> entry(path, stored) }
    }

    override suspend fun stat(path: String): RemoteEntry? {
        call("stat $path")
        return key(path)?.let { entry(it, files.getValue(it)) }
    }

    override suspend fun download(
        path: String,
        toLocalPath: String,
    ) {
        call("download $path")
        val stored = key(path)?.let(files::get) ?: throw IOException("Not found on the remote: $path")
        Files.write(Paths.get(toLocalPath), stored.bytes)
    }

    override suspend fun upload(
        fromLocalPath: String,
        path: String,
    ) {
        call("upload $path")
        val bytes = Files.readAllBytes(Paths.get(fromLocalPath))
        files[key(path) ?: path] = Stored(bytes, clock.nowMillis())
    }

    override suspend fun move(
        from: String,
        to: String,
    ) {
        call("move $from")
        val source = key(from) ?: throw IOException("Not found on the remote: $from")
        val stored = files.remove(source)!!
        // rclone's move replaces a file at the destination; a case-only rename lands on the new case.
        key(to)?.let(files::remove)
        files[to] = stored
    }

    override suspend fun delete(path: String) {
        call("delete $path")
        val removed = files.remove(key(path) ?: throw IOException("Not found on the remote: $path"))!!
        if (NpnPaths.isDocumentPath(path)) judgeDelete(path, sha256Bytes(removed.bytes))
    }

    /**
     * A relink lets the old document's copy go because the new one stands for it. With the new one's
     * bytes in no folder and not here, though neither was trashed nor deleted by any replica's
     * journal, the last copy taken was the document's last of all.
     */
    private fun judgeDelete(
        path: String,
        hash: String,
    ) {
        fun held(doc: String) = holds(doc) || folders.any { it.holdsCopy(doc, except = "") }
        if (held(hash)) return
        val objects = HashMap(files.mapValues { it.value.bytes })
        folders.forEach { objects += it.allFiles() }
        val state =
            JournalFolder.fold(
                objects
                    .filterKeys {
                        JournalPaths.classify(
                            it,
                        ) is JournalPath.ObjectV2
                    }.values
                    .flatMap(::journalEventsIn),
            )
        val successor = state.resolveDocId(hash)
        val gone = listOf(hash, successor).any { state.isDeleted(it) || state.isTrashed(it) }
        if (successor == hash || gone || held(successor)) return
        violations +=
            "'$path', the last copy of ${hash.take(HASH_SHOWN)}, went for ${successor.take(HASH_SHOWN)}, " +
            "whose bytes are nowhere"
    }

    /** Whether a file on the remote holds [hash]: the library's copy there, which a pass brings back. */
    fun holds(hash: String): Boolean = files.values.any { sha256Bytes(it.bytes) == hash }

    /** The remote's trash entries ([NpnPaths.TRASH_DIR]), each with the hash of the bytes it holds. */
    fun trashHashes(): Map<String, String> =
        files
            .filterKeys { it.startsWith("${NpnPaths.TRASH_DIR}/") }
            .mapValues { (_, stored) -> sha256Bytes(stored.bytes) }

    /** The file at [path] as a listing shows it, with its SHA-256 whatever the options say, or null. */
    fun fileAt(path: String): RemoteEntry? =
        key(path)?.let { found ->
            val stored = files.getValue(found)
            entry(found, stored).copy(sha256 = sha256Bytes(stored.bytes))
        }

    /**
     * The first entry of a replica's cloud manifest ([deviceDb]) that names another document than
     * the remote file it describes holds, or null. A pass trusts an entry while its file keeps the
     * size and mtime it recorded, and identifies the file again only once they change, so a wrong one
     * (a move or an upload another device's upload or move overwrote before the pass looked at the
     * result) is believed for good: the replica takes the document for one the remote holds, and its
     * other copies there for extras to delete.
     */
    suspend fun wrongManifestEntry(deviceDb: DeviceDatabase): String? =
        deviceDb
            .rows("SELECT remotePath, size || ':' || mtime, docId FROM sync_remote_entries WHERE kind = 'document'")
            .firstNotNullOfOrNull { (path, stat, docId) ->
                fileAt(path!!)
                    ?.takeIf { stat == "${it.size}:${it.mtimeMillis}" }
                    ?.sha256
                    ?.takeIf { docId != null && it != docId }
                    ?.let { held -> "${docId!!.take(HASH_SHOWN)} at '$path', which holds ${held.take(HASH_SHOWN)}" }
            }

    /** The remote's paths with a short hash each, for a failure report. */
    fun describe(): List<String> = files.map { (path, stored) -> "$path=${sha256Bytes(stored.bytes).take(HASH_SHOWN)}" }

    private suspend fun call(what: String) {
        delay(random.nextLong(1, MAX_LATENCY_MILLIS))
        if (faultsOn && random.chance(options.failPercent)) throw IOException("Simulated remote failure: $what")
    }

    private fun key(path: String): String? =
        when {
            path in files -> path
            options.caseInsensitive -> files.keys.firstOrNull { it.equals(path, ignoreCase = true) }
            else -> null
        }

    private fun entry(
        path: String,
        stored: Stored,
    ) = RemoteEntry(
        path = path,
        size = stored.bytes.size.toLong(),
        mtimeMillis = stored.mtime,
        sha256 = if (options.reportsHashes) sha256Bytes(stored.bytes) else null,
        dropboxHash =
            if (options.reportsDropboxHash) {
                DropboxContentHash().apply { update(stored.bytes, stored.bytes.size) }.hex()
            } else {
                null
            },
    )

    private companion object {
        const val MAX_LATENCY_MILLIS = 200L
        const val HASH_SHOWN = 8
    }
}
