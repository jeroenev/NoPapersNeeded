package dev.npn.core.sim

import dev.npn.core.fs.NpnPaths
import dev.npn.core.fs.sha256Bytes
import dev.npn.core.journal.JournalEvent
import dev.npn.core.journal.JournalOp

/**
 * The app's removal of [docId]'s last copy in this folder, when that was its latest loss here; null
 * otherwise, and for a document another device brought back since (an import of a deleted document's
 * bytes) whose event came here before its file: this device took its copy while the journal had the
 * document deleted, and the file is on its way (seed 12230281). That excuses the removal only while
 * the bytes are held elsewhere: with no copy left to come, the app took the last one.
 */
internal fun InMemoryLibraryFileSystem.tookOnlyCopy(docId: String): LossAt? =
    losses
        .recordsOf(docId)
        .lastOrNull { it.lastHere }
        ?.takeIf { it.loss == Loss.APP }
        ?.takeUnless {
            deleteAuthority.undeletedElsewhere(docId, publications::isOwnObject) && heldElsewhere(docId, NO_PATH)
        }

/**
 * Whether [path] is a bake's temporary file that the app may delete as a spare: its document's path
 * here holds the same bytes ([hash]), and so does another replica's folder. The sync tool may be
 * about to replace the document's own file, which the app cannot see; that is the tool's to answer
 * for, as it would be had it come a moment after the delete (seed 6244535). With the bytes held
 * nowhere else the delete still needs a fact behind it.
 */
internal fun InMemoryLibraryFileSystem.isSpareBake(
    path: String,
    hash: String,
): Boolean {
    val document = NpnPaths.Temp.bakedDocument(path)?.let(::bytesAt) ?: return false
    return sha256Bytes(document) == hash && heldElsewhere(hash, path)
}

/** The path to leave out when every path counts. */
private const val NO_PATH = ""

/**
 * Whether the app holds an authorizing fact each time it takes from one folder the last copy there of
 * a document's bytes (a delete with no other of the library's copies left in that folder): the
 * folder's journal has the document deleted for good, in the trash, or superseded by a relink. A
 * delete with no such fact is the shape of every last-copy loss the simulation found (a dual
 * retirement, a rollback, a purge of a restored document), caught here at the delete itself rather
 * than once the sync tool has carried it to the last replica.
 *
 * [journalObjects] gives the folder's published journal objects by path; each is decoded once, as
 * an object never changes.
 */
class SimDeleteAuthority(
    private val journalObjects: () -> Map<String, ByteArray>,
) {
    private val decoded = HashMap<String, List<JournalEvent>>()

    /** Each delete of a last copy here that no fact in this folder's journal allowed. */
    val violations = ArrayList<String>()

    /**
     * Off for a harness test of the last-copy check across replicas, whose "app" deletes with no
     * fact on purpose; that check, not this one, is what such a test is about.
     */
    var enabled = true

    /** The app took the bytes hashing to [hash] from [path] at [atMillis], no other copy of them left here. */
    fun tookLastCopy(
        path: String,
        hash: String,
        atMillis: Long,
        history: () -> List<String>,
    ) {
        // Only a document's bytes are judged: the library's own folders, the trash and the keep
        // store, not the journal's staging files or the other internals under `.npn/`.
        val internal =
            path.startsWith("${NpnPaths.NPN_DIR}/") && !path.startsWith("${NpnPaths.TRASH_DIR}/") &&
                !path.startsWith("${NpnPaths.KEEP_DIR}/")
        if (!enabled || internal || authority(hash) != null) return
        violations +=
            "t=$atMillis the app deleted '$path', the last copy here of ${hash.take(ID)}, with no tombstone, " +
            "trash or relink of it in this folder's journal (${history().joinToString("; ")})"
    }

    /**
     * Whether [hash] is shown again and the last event in this folder's journal that undid its delete
     * came from another device: its object is none this folder's app published ([ownObject], by the
     * object's bytes). That device had the document's file then. A restore from the trash is no such
     * event, as a device can publish one without the file.
     */
    fun undeletedElsewhere(
        hash: String,
        ownObject: (ByteArray) -> Boolean,
    ): Boolean {
        if (authority(hash) != null) return false
        val returned =
            journalObjects()
                .flatMap { (path, bytes) ->
                    decoded.getOrPut(path) { journalEventsIn(bytes) }.map { it to bytes }
                }.filter { (event, _) -> event.doc == hash && event.op is JournalOp.DocUndelete }
                .maxByOrNull { (event, _) -> event.hlc } ?: return false
        return !ownObject(returned.second)
    }

    /** What in this folder's journal lets the app delete [hash]'s bytes, or null when nothing does. */
    fun authority(hash: String): String? {
        val events =
            journalObjects()
                .flatMap { (path, bytes) -> decoded.getOrPut(path) { journalEventsIn(bytes) } }
                .filter { it.doc == hash }
                .sortedBy { it.hlc }

        fun last(vararg kinds: String) = events.lastOrNull { it.op.wire in kinds }?.op?.wire
        return when {
            events.any { it.op is JournalOp.Relink } -> "relink"

            last(JournalOp.DocDelete.WIRE, JournalOp.DocUndelete.WIRE) == JournalOp.DocDelete.WIRE -> "tombstone"

            last(JournalOp.DocTrash.WIRE, JournalOp.DocRestore.WIRE, JournalOp.DocUndelete.WIRE) ==
                JournalOp.DocTrash.WIRE -> "trash"

            else -> null
        }
    }

    private companion object {
        const val ID = 8
    }
}
