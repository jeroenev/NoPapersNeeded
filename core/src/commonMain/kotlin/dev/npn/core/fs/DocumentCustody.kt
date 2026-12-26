package dev.npn.core.fs

import dev.npn.core.util.EpochClock
import dev.npn.core.util.IdSource
import dev.npn.core.util.NpnLog
import dev.npn.core.util.Sensitive.Kind.DOCUMENT
import dev.npn.core.util.SystemEpochClock
import dev.npn.core.util.info
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.sensitive
import dev.npn.core.util.warn

/**
 * Keeps a document's bytes safe while the app takes its file from its path, a crash part way
 * included: a trash into the keep store, a bake in place, an import taken back. It holds what those
 * need together, so each says what it takes and none wires the parts itself:
 * - the keep store ([store]), and whether this device writes it ([KeepCapability]);
 * - the episode a copy is kept in, a time taken before the event it is kept for ([episode]);
 * - the recovery name a file leaves its path under ([reapClaimed], [settingAside]);
 * - the note of an operation, made before its first effect and closed after its last ([OperationLog]),
 *   by which [recover] settles one a crash or a failure cut short.
 *
 * What the journal says is always the caller's to give: this package reads no journal.
 */
internal class DocumentCustody(
    private val fs: LibraryFileSystem,
    /** This installation's id, which names its staging files in the keep store ([KeepStore]). */
    installationId: String,
    private val capability: KeepCapability = KeepCapability(),
    private val operations: OperationLog = OperationLog.None,
    private val clock: EpochClock = SystemEpochClock,
    private val log: NpnLog = NpnLog.None,
    private val ids: IdSource = IdSource.Random,
) {
    /** The keep store, read whatever the capability says; its copies go by the purge and a delete for good. */
    val store = KeepStore(fs, installationId, ids)

    /**
     * Where this session's bakes in place keep their originals while they swap: a rescan between a
     * bake's move aside and its restore or relink sees the document there, and leaves its file be.
     */
    val bakeAsides = BakeAsides()

    private val gate = DeleteGate(fs)

    /** Whether this device writes the keep store now, so a trash may leave its copy only there. */
    val keeps: Boolean get() = capability.isOpen

    /**
     * The episode of a copy about to be kept: taken before the event it is kept for, so it is no later
     * than that event, which the purge goes by.
     */
    fun episode(): Long = clock.nowMillis()

    /** A fresh recovery name beside [path], an ordinary PDF's, which the next rescan indexes. */
    fun recoveryPath(path: String): String = NpnPaths.Temp.recoveryPath(beside = path, nonce = ids.next())

    /** [DeleteGate.reapClaimed] with the file claimed under a fresh recovery name. */
    suspend fun reapClaimed(
        path: String,
        docId: String,
        authority: DeleteAuthority,
        checked: FileMeta? = null,
    ): Boolean = gate.reapClaimed(path, recoveryPath(path), docId, authority, checked)

    /**
     * Keep the document [docId]'s bytes at [from], in [episodeMillis], before they are deleted. Returns
     * whether they may go: the store holds them now, or it is not written ([keeps]). False when the
     * store did not take them (other bytes at [from], or its staging copy gone before it was
     * published, as when a sync tool carries another device's sweep of it back); throws when the copy
     * fails.
     */
    suspend fun keptIfWritten(
        from: String,
        docId: String,
        episodeMillis: Long,
    ): Boolean {
        if (keeps) return store.put(from, docId, episodeMillis) != null
        // Said where it is decided: the gate may open before the file goes (the simulation checks this).
        log.info(unkept(docId))
        return true
    }

    /**
     * Note the trash of the document [docId], whose file at [path] has the stat [held], before its
     * event; the [TrashHandover] then takes the file into the keep store once that event stands. Cut
     * short in between, the file stays where it was with that stat: in the trash, its file back, as
     * the journal has it, until [recover] finishes it.
     */
    suspend fun handOver(
        docId: String,
        path: String,
        held: FileMeta,
    ): TrashHandover {
        val episode = episode()
        val trash = FileOperation.TrashKept(docId, path, recoveryPath(path), held.size, held.mtimeMillis, episode)
        return TrashHandover(operations.note(trash), trash)
    }

    /** One trash's file on its way into the keep store ([handOver]). */
    inner class TrashHandover(
        private val id: String,
        private val trash: FileOperation.TrashKept,
    ) {
        /** Take the file into the keep store and from its path, its trash's event standing. */
        suspend fun finish() {
            intoStore(trash)
            operations.done(id)
        }

        /** The trash returned or threw: what it left open is the next rescan's to settle. */
        fun release() = operations.release(id)
    }

    /**
     * Take [trash]'s file at its path into the keep store, then delete it: a copy published under its
     * hash and verified, then the file claimed under its recovery name and deleted once the claimed
     * file proves the document's ([DeleteGate.reapClaimed]). A file another process wrote over
     * meanwhile fails the copy's verification, or the claim's, and stays. Returns whether the store
     * holds the bytes.
     */
    private suspend fun intoStore(trash: FileOperation.TrashKept): Boolean {
        val kept = store.put(trash.path, trash.docId, trash.episodeMillis) ?: return false
        gate.reapClaimed(trash.path, trash.aside, trash.docId, DeleteAuthority.ExtraCopy(kept))
        return true
    }

    /**
     * Run [swap], a bake in place of the document [docId] at [path] for the bytes [baked], which moves
     * its original aside under the recovery name it is handed. That name is held ([bakeAsides]) and
     * the bake noted before the move, until the original is back or gone ([OriginalAside.done]): a
     * crash in between is settled by whether the relink stands.
     */
    suspend fun <T> settingAside(
        docId: String,
        path: String,
        baked: String,
        swap: suspend (OriginalAside) -> T,
    ): T {
        val bake = FileOperation.Bake(docId, path, recoveryPath(path), baked)
        return bakeAsides.holding(bake.aside) {
            val id = operations.note(bake)
            // Before the relink: the original's episode in the keep store is no later than it.
            val original = OriginalAside(id, bake, episode())
            try {
                swap(original)
            } finally {
                operations.release(id)
            }
        }
    }

    /** The original a bake keeps at [path] while it swaps ([settingAside]). */
    inner class OriginalAside(
        private val id: String,
        private val bake: FileOperation.Bake,
        private val episodeMillis: Long,
    ) {
        val path: String get() = bake.aside

        /** Keep the original, its relink standing, before it is deleted ([keptIfWritten]). */
        suspend fun kept(): Boolean = keptIfWritten(bake.aside, bake.docId, episodeMillis)

        /** The original is back at its path, or gone. */
        suspend fun done() = operations.done(id)
    }

    /**
     * The recovery names under which bakes still open keep their originals: one still under way, or
     * one whose original waits for the keep store to take it ([settleBake]). The rescan leaves those
     * files to their bake's recovery rather than delete them as superseded originals.
     */
    suspend fun owedOriginals(): Set<String> =
        operations.open().mapNotNullTo(HashSet()) { (it.operation as? FileOperation.Bake)?.aside }

    /**
     * Settle every operation a crash or a failure left open ([OperationLog.leftOpen]) by what
     * [journal] says now, not by guesses from file names; run under the writer lock, before a rescan
     * reads the folder:
     * - a trash into the keep store whose event stands, its file still at its path with the stat it
     *   proved, is finished: the file goes into the store and leaves its path. An event that never
     *   stood, or a restore since, leaves the file where it is;
     * - a bake whose relink stands has its original, still aside, kept and deleted; while the keep
     *   store does not take it, the original stays aside and the bake open, and the rescan leaves the
     *   file be ([owedOriginals]). One whose relink never stood gets its original back at its path
     *   when that is free, or deletes the aside copy when the path holds the original again.
     *   Otherwise the original stays under its recovery name, an ordinary PDF, for the rescan.
     *
     * An operation still under way is left alone; one whose settling fails stays open, and the next
     * rescan tries again.
     */
    suspend fun recover(journal: DocumentFacts) {
        for (open in operations.leftOpen()) {
            val operation = open.operation
            runCatchingCancellable {
                val settled =
                    when (operation) {
                        is FileOperation.TrashKept -> {
                            finishTrash(operation, journal)
                            true
                        }

                        is FileOperation.Bake -> {
                            settleBake(operation, open.notedAtMillis, journal)
                        }
                    }
                if (settled) operations.done(open.id)
            }.onFailure {
                val what = if (operation is FileOperation.Bake) "bake" else "trash"
                log.warn("Finishing the $what of ${operation.docId} a crash cut short failed", it)
            }
        }
    }

    private suspend fun finishTrash(
        trash: FileOperation.TrashKept,
        journal: DocumentFacts,
    ) {
        val docId = trash.docId
        if (!journal.isTrashed(docId) && !journal.isDeleted(docId)) return
        // Claimed already, the crash came before its delete: what it claimed is checked by its hash.
        if (fs.holds(trash.aside, docId)) {
            store.put(trash.aside, docId, trash.episodeMillis)?.let { kept ->
                gate.reap(trash.aside, docId, DeleteAuthority.ExtraCopy(kept))
            }
            return
        }
        val meta = fs.stat(trash.path)?.takeIf { !it.isDirectory } ?: return
        if (!meta.hasStoredStat(trash.size, trash.mtimeMillis) || !fs.holds(trash.path, docId)) return
        if (intoStore(trash)) {
            log.info("Finished the trash of $docId a crash cut short: its file went into the keep store")
        }
    }

    /**
     * Settle [bake], noted at [notedAtMillis]; false while its original waits under its recovery name
     * for the keep store to take it, which leaves it open for the next rescan.
     */
    private suspend fun settleBake(
        bake: FileOperation.Bake,
        notedAtMillis: Long,
        journal: DocumentFacts,
    ): Boolean {
        val docId = bake.docId
        if (!fs.holds(bake.aside, docId)) return true
        val where = sensitive(bake.aside, DOCUMENT)
        when {
            journal.successorOf(docId) != docId -> {
                // Noted before the relink: an episode no later than it.
                if (!keptIfWritten(bake.aside, docId, notedAtMillis)) {
                    log.warn("The original of a bake stays at $where until the keep store takes it")
                    return false
                }
                gate.reap(bake.aside, docId, DeleteAuthority.Superseded(journal))
                log.info("Removed the original of a bake a crash cut short, its relink standing, from $where")
            }

            !fs.exists(bake.path) -> {
                fs.move(bake.aside, bake.path)
                log.info("Put back the original of a bake a crash cut short, its relink never published, from $where")
            }

            fs.holds(bake.path, docId) -> {
                gate.reap(bake.aside, docId, DeleteAuthority.ExtraCopy(bake.path))
            }

            else -> {
                log.warn("The original of a bake a crash cut short stays at $where: its path holds another file")
            }
        }
        return true
    }

    companion object {
        /** Logged as the document [docId]'s bytes go without a copy, the keep store not written ([keeps]). */
        fun unkept(docId: String) = "Keeping no copy of $docId: not every device is known to read the keep store"
    }
}
