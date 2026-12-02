package dev.npn.core.sim

import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes

/**
 * Deliver an armed [SimFaults.Landing] at [path] just before the app's [method] takes the file
 * there away: a new file, another device's, renamed into place over it as a sync tool delivers one.
 * It lands only where another device writes, and only over a file the library can spare:
 * - at a document path (no temporary or internal name, nothing under `.npn/`, where every name
 *   another device writes holds the bytes it names), and not a recovery name the app here put the
 *   file under ([isOwnAside]: its nonce is this device's alone);
 * - over a file whose bytes this folder's journal has deleted for good or relinked
 *   ([SimDeleteAuthority]), has in the trash while the trash or keep store here holds them too, or
 *   that another document path here holds. Over a document's only file at a document path (a move's
 *   claim, a trashed document's file still at its path, which a restore takes back, or a restored
 *   one whose keep-store copy the purge takes by the retention), it would be another device taking
 *   the document, which the outside world's overwrites already do; there it stays armed for the next
 *   removal.
 *
 * It is the outside world's change: the sync tool the simulation models did not carry it from any
 * replica, so what it replaces is no loss of the app's, and the tool's next scan carries it on as
 * this device's file.
 */
internal fun InMemoryLibraryFileSystem.deliverBefore(
    method: FsMethod,
    path: String,
) {
    val landing = faults.armedFor(method) ?: return
    val held = bytesAt(path) ?: return
    if (!NpnPaths.isDocumentPath(path) || isOwnAside(path)) return
    if (!canSpare(path, sha256Bytes(held))) return
    faults.landed(landing)
    val temp = SimNames.syncTemp(path, SyncTool.SYNCTHING)
    externalWriteAtomic(temp, landing.bytes)
    externalMove(temp, path)
    faults.onLanding("a delivery of ${landing.shortHash} landed at '$path' before the app's $method of it")
}

/**
 * Whether the library can spare the file at [path], holding the bytes hashing to [hash]: they are
 * gone for good, or in the trash with a copy there, or another document path holds them. A copy in
 * the trash or keep store of a live document keeps nothing: the purge takes it by the retention.
 */
private fun InMemoryLibraryFileSystem.canSpare(
    path: String,
    hash: String,
): Boolean =
    when (deleteAuthority.authority(hash)) {
        "tombstone", "relink" -> true
        "trash" -> holdsCopy(hash, except = path)
        else -> false
    } ||
        allFiles().any { (other, bytes) ->
            other != path && NpnPaths.isDocumentPath(other) && !syncPending.removing(other) &&
                sha256Bytes(bytes) == hash
        }

/**
 * Whether the file at [path] is under a recovery name and the app put it there, as its path's last
 * change says: neither the sync tool nor another process wrote it.
 */
private fun InMemoryLibraryFileSystem.isOwnAside(path: String): Boolean {
    if (!NpnPaths.Temp.isRecovery(path)) return false
    val last = historyOf(path).lastOrNull() ?: return false
    return OTHERS.none { it in last }
}

/** How [InMemoryLibraryFileSystem.historyOf] names a change the app did not make. */
private val OTHERS = listOf(" sync -> ", " external -> ")
