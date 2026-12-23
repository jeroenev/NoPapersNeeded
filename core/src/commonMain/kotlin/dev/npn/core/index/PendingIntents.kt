package dev.npn.core.index

import dev.npn.core.db.PendingOpDao
import dev.npn.core.db.PendingOpEntity
import dev.npn.core.fs.FileOperation
import dev.npn.core.fs.OpenOperation
import dev.npn.core.fs.OperationLog
import dev.npn.core.util.EpochClock
import dev.npn.core.util.IdSource
import dev.npn.core.util.NpnLog
import dev.npn.core.util.runLogged
import dev.npn.core.util.warn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * This device's durable intents (`device.db`'s `pending_ops`): the [OperationLog] of
 * [dev.npn.core.fs.DocumentCustody], which decides what becomes of one a crash cut short. This only
 * stores them, and knows which are this session's own, still under way.
 */
internal class PendingIntents(
    private val dao: PendingOpDao,
    private val clock: EpochClock,
    private val log: NpnLog = NpnLog.None,
    private val ids: IdSource = IdSource.Random,
) : OperationLog {
    /** The intents of this session's operations still under way, which no recovery may touch. */
    private val mine = MutableStateFlow(emptySet<String>())

    override suspend fun note(operation: FileOperation): String {
        val id = ids.next()
        mine.update { it + id }
        dao.open(operation.toEntity(id, createdAt = clock.nowMillis()))
        return id
    }

    override suspend fun done(id: String) {
        dao.close(id)
        release(id)
    }

    override fun release(id: String) = mine.update { it - id }

    override suspend fun open(): List<OpenOperation> = dao.all().mapNotNull(::read)

    override suspend fun leftOpen(): List<OpenOperation> =
        dao.all().filter { op -> op.id !in mine.value }.mapNotNull { op ->
            read(op).also {
                if (it == null) {
                    log.warn("Dropping an operation of a kind this build does not know: ${op.kind}")
                    log.runLogged("Dropping it") { dao.close(op.id) }
                }
            }
        }

    /** The operation [op] notes, or null when this build cannot read it. */
    private fun read(op: PendingOpEntity): OpenOperation? {
        val aside = op.other ?: return null
        val operation =
            when (op.kind) {
                TRASH_KEPT -> {
                    FileOperation.TrashKept(
                        op.docId,
                        op.path,
                        aside,
                        size = op.size ?: return null,
                        mtimeMillis = op.mtime ?: return null,
                        episodeMillis = op.target?.toLongOrNull() ?: op.createdAt,
                    )
                }

                BAKE -> {
                    FileOperation.Bake(op.docId, op.path, aside, baked = op.target.orEmpty())
                }

                else -> {
                    return null
                }
            }
        return OpenOperation(op.id, op.createdAt, operation)
    }

    private fun FileOperation.toEntity(
        id: String,
        createdAt: Long,
    ): PendingOpEntity =
        when (this) {
            is FileOperation.TrashKept -> {
                PendingOpEntity(
                    id,
                    TRASH_KEPT,
                    docId,
                    path,
                    other = aside,
                    target = episodeMillis.toString(),
                    size = size,
                    mtime = mtimeMillis,
                    createdAt = createdAt,
                )
            }

            is FileOperation.Bake -> {
                PendingOpEntity(id, BAKE, docId, path, other = aside, target = baked, createdAt = createdAt)
            }
        }

    private companion object {
        const val TRASH_KEPT = "trash-kept"
        const val BAKE = "bake"
    }
}
