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
import java.nio.file.Path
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
    /**
     * Whether an upload shows at its final name from its first byte on, as on a WebDAV server that
     * writes in place: a listing meanwhile shows the part that is there, and one cut short (its app
     * killed, the connection gone) leaves that part behind.
     */
    val writesInPlace: Boolean = false,
)

/**
 * The cloud remote every replica's session syncs through: one [RemoteStore] in memory, behind the
 * real sync engine ([dev.npn.core.sync.SyncEngine]) each session runs, as rclone is behind it in
 * production. Each call waits a seeded stretch of virtual time, so passes of several replicas and
 * their sessions' own work interleave, and fails now and then while [faultsOn]. Uploads take the
 * virtual clock's time as their mtime; a move keeps it, as the consumer clouds do. With
 * [CloudOptions.caseInsensitive] a path names whatever file its case-folded form does, and a write
 * to it replaces that file under its existing name. With [CloudOptions.writesInPlace] an upload can
 * stop partway, and then the remote is often gone for a while, for the uploader's cleanup too.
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

    /** The start of [whole] an upload under way, or cut short, left on the remote, from [staging]. */
    private class Partial(
        val whole: ByteArray,
        val left: Stored,
        val staging: Path,
    ) {
        /** Another device installed it: a document of the library since, which its journal may name. */
        var installedElsewhere = false

        val hash = sha256Bytes(whole)

        /** Whether the device whose upload left it has the whole document. */
        fun wholeIn(folders: Map<Path, InMemoryLibraryFileSystem>): Boolean =
            folders.getValue(staging).holdsCopy(hash, except = "")
    }

    private val files = TreeMap<String, Stored>()

    /** By path, the partial file last put there: still there while [files] holds its [Partial.left]. */
    private val partials = HashMap<String, Partial>()

    /** The partial files downloaded, by the scratch file each went to. */
    private val fetchedPartials = HashMap<Path, Partial>()

    /** Those whose device had the whole document as it downloaded them. */
    private val knownForPartial = HashSet<Path>()

    /** Every call fails until this virtual time, after an upload cut short by a lost connection. */
    private var unreachableUntil = 0L

    /** Off while the simulation brings everything to rest: a full sync must be able to converge. */
    var faultsOn = true

    /**
     * The replicas' folders, where a document deleted here may still have a copy ([violations]), each
     * by the staging directory its transfers pass through.
     */
    private val folders = LinkedHashMap<Path, InMemoryLibraryFileSystem>()

    /**
     * Each delete here of the last copy of a document linked to one whose bytes are nowhere either,
     * and each partial file a device installed that its own upload left ([judgeInstall]).
     */
    val violations = ArrayList<String>()

    /** A replica syncs its folder [fs] with this remote, its transfers passing through [staging]. */
    fun connect(
        staging: Path,
        fs: InMemoryLibraryFileSystem,
    ) {
        folders[staging] = fs
        fs.onImport = { source -> source.startsWith(staging).also { if (it) judgeInstall(source) } }
    }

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
        val found = key(path) ?: throw IOException("Not found on the remote: $path")
        val stored = files.getValue(found)
        val scratch = Paths.get(toLocalPath)
        partials[found]?.takeIf { it.left === stored }?.let {
            fetchedPartials[scratch] = it
            if (it.staging == scratch.parent && it.wholeIn(folders)) knownForPartial.add(scratch)
        }
        Files.write(scratch, stored.bytes)
    }

    override suspend fun upload(
        fromLocalPath: String,
        path: String,
    ) {
        call("upload $path")
        val source = Paths.get(fromLocalPath)
        val bytes = Files.readAllBytes(source)
        // PDFs alone: a sidecar cut short makes two devices send it again every pass (issue #171).
        if (options.writesInPlace && NpnPaths.fileName(path).endsWith(".pdf")) {
            val target = key(path) ?: path
            // At most half, so never up to the end marker, which makes a file a whole PDF. Nothing, or
            // at least the header, without which no page of what another device takes in draws.
            val sent = bytes.copyOf(random.nextInt(bytes.size / 2 + 1))
            val left = Stored(if (SimPdf.isPdf(sent)) sent else ByteArray(0), clock.nowMillis())
            files[target] = left
            partials[target] = Partial(bytes, left, source.parent)
            if (faultsOn && options.failPercent > 0 && random.chance(CUT_SHORT_PERCENT)) {
                unreachableUntil = clock.nowMillis() + random.nextLong(MAX_OUTAGE_MILLIS)
                throw IOException("Simulated connection lost during the upload: $path")
            }
            call("the rest of the upload $path")
        }
        files[key(path) ?: path] = Stored(bytes, clock.nowMillis())
    }

    /**
     * A device installed what it downloaded to [scratch]. A partial file its own upload left is no
     * document while its folder has the whole one, then and now: installed, it is a corrupt extra
     * document in every library (issue #38). One another device's upload left is not judged:
     * a device without the whole document cannot tell it from a damaged PDF of another tool, and once
     * one has it installed, it is a document like any other to the rest.
     */
    private fun judgeInstall(scratch: Path) {
        val partial = fetchedPartials.remove(scratch) ?: return
        if (partial.staging != scratch.parent) partial.installedElsewhere = true
        val known = knownForPartial.remove(scratch)
        if (!known || partial.installedElsewhere || !partial.wholeIn(folders)) return
        violations +=
            "cloud sync installed ${partial.left.bytes.size} of the ${partial.whole.size} bytes of " +
            "${partial.hash.take(HASH_SHOWN)}, left by this device's own upload cut short, as a document"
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
        fun held(doc: String) = holds(doc) || folders.values.any { it.holdsCopy(doc, except = "") }
        if (held(hash)) return
        val objects = HashMap(files.mapValues { it.value.bytes })
        folders.values.forEach { objects += it.allFiles() }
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
            "cloud sync deleted '$path', the last copy of ${hash.take(
                HASH_SHOWN,
            )}, went for ${successor.take(HASH_SHOWN)}, " +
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
        if (faultsOn && clock.nowMillis() < unreachableUntil) throw IOException("Simulated remote unreachable: $what")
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

        /** Percent of uploads cut short by a lost connection, where the remote's calls fail at all. */
        const val CUT_SHORT_PERCENT = 10
        const val MAX_OUTAGE_MILLIS = 2_000L
    }
}
