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
 * Whether [path] is a bake's temporary file that the app may delete as a spare, another replica
 * holding the same bytes ([hash]), for either of two reasons; with the bytes held nowhere else the
 * delete still needs a fact behind it:
 * - its document's path here holds them too. The sync tool may be about to replace the document's
 *   own file, which the app cannot see; that is the tool's to answer for, as it would be had it come
 *   a moment after the delete (seed 6244535);
 * - only another device's bake made them a document, by a relink the app had not read when it asked
 *   for the delete ([SimDeleteAuthority.relinkedUnread]). To the app they were its own failed bake's
 *   output then, as they were until that object landed (seed 79000282). Once the app read the
 *   relink, they are a document's bytes, which it may not delete.
 */
internal fun InMemoryLibraryFileSystem.isSpareBake(
    path: String,
    hash: String,
): Boolean {
    val document = NpnPaths.Temp.bakedDocument(path) ?: return false
    if (!heldElsewhere(hash, path)) return false
    return bytesAt(document)?.let(::sha256Bytes) == hash ||
        deleteAuthority.relinkedUnread(path, hash, publications::isOwnObject)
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

    /** The journal files the app read here, in the order it first did: from then on it may know what each says. */
    private val journalRead = LinkedHashSet<String>()

    /** How many of [journalRead] the app had read when it last asked for the delete of each path. */
    private val readBeforeDelete = HashMap<String, Int>()

    /** The app asks for [method] at [path], which takes effect a moment later. */
    fun asked(
        method: FsMethod,
        path: String,
    ) {
        if (method == FsMethod.READ && path.startsWith("${NpnPaths.JOURNAL_DIR}/")) journalRead += path
        if (method == FsMethod.DELETE) readBeforeDelete[path] = journalRead.size
    }

    /**
     * Whether every relink onto [hash] in this folder is another device's ([ownObject] says which are
     * not), whose object the app had not read when it asked for the delete of [path].
     */
    fun relinkedUnread(
        path: String,
        hash: String,
        ownObject: (ByteArray) -> Boolean,
    ): Boolean {
        val known = journalRead.take(readBeforeDelete[path] ?: journalRead.size)
        return journalObjects()
            .filter { (at, bytes) ->
                decoded.getOrPut(at) { journalEventsIn(bytes) }.any { (it.op as? JournalOp.Relink)?.newDoc == hash }
            }.all { (relink, bytes) -> relink !in known && !ownObject(bytes) }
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
