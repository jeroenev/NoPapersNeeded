package dev.npn.core.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import dev.npn.core.journal.EventCopies

class MetadataIdentityCollision(
    message: String,
) : IllegalStateException(message)

private fun validateActor(
    existing: MetadataTransactionActorEntity?,
    incoming: MetadataTransactionActorEntity,
) {
    if (existing != null && existing.objectHash != incoming.objectHash) {
        throw MetadataIdentityCollision("Transaction actor ${incoming.actorId} belongs to multiple objects")
    }
}

/** One event of the source at [sourcePath], and another source that holds it too, if any. */
data class EventHolder(
    val sourcePath: String,
    val eventDeviceId: String,
    val eventSequence: Long,
    val holderPath: String?,
)

/** What recording a source's events changed in the event table ([MetadataProjectionDao.ingest]). */
data class IngestedEvents(
    /** The events new to the table: the ones no fold has seen yet. */
    val inserted: List<MetadataEventEntity>,
    /**
     * Whether a stored event now holds a richer copy of itself ([EventCopies]). A fold that has the
     * poorer copy takes the richer one in only by folding again in full.
     */
    val enriched: Boolean,
) {
    companion object {
        val NONE = IngestedEvents(emptyList(), enriched = false)
    }
}

/**
 * The canonical JSON the table keeps for the identity of [incoming], which it holds as [stored]: the
 * same, or of two copies where one lacks only keys of the other (a build that does not know them
 * encoded the event again), the richer. Any other difference is a collision.
 */
private fun keptCopy(
    stored: MetadataEventEntity,
    incoming: MetadataEventEntity,
): String {
    if (stored.canonicalJson == incoming.canonicalJson) return stored.canonicalJson
    return EventCopies.richer(stored.canonicalJson, incoming.canonicalJson)
        ?: throw MetadataIdentityCollision(
            "Event identity ${incoming.deviceId}:${incoming.sequence} has conflicting content",
        )
}

private fun validateHlc(
    existing: MetadataEventEntity?,
    incoming: MetadataEventEntity,
) {
    if (existing != null && (existing.deviceId != incoming.deviceId || existing.sequence != incoming.sequence)) {
        throw MetadataIdentityCollision(
            "Distinct events share HLC ${incoming.hlcPhysical}:${incoming.hlcCounter}:${incoming.hlcDevice}",
        )
    }
}

@Dao
interface MetadataProjectionDao {
    @Query("SELECT * FROM metadata_events WHERE deviceId = :deviceId AND sequence = :sequence")
    suspend fun event(
        deviceId: String,
        sequence: Long,
    ): MetadataEventEntity?

    @Query(
        "SELECT * FROM metadata_events WHERE hlcPhysical = :physical AND hlcCounter = :counter " +
            "AND hlcDevice = :device LIMIT 1",
    )
    suspend fun eventAtHlc(
        physical: Long,
        counter: Int,
        device: String,
    ): MetadataEventEntity?

    /** Every event, ordered by HLC. A test seam: a fold of the whole journal reads [allEventJson]. */
    @Query("SELECT * FROM metadata_events ORDER BY hlcPhysical, hlcCounter, hlcDevice")
    suspend fun allEvents(): List<MetadataEventEntity>

    /**
     * The canonical JSON of every event, in no particular order: all a fold of the whole journal needs,
     * as it comes out the same in any order ([dev.npn.core.journal.FoldedState]). A third of the time
     * of [allEvents], which reads seven more columns and walks an index to order them.
     */
    @Query("SELECT canonicalJson FROM metadata_events")
    suspend fun allEventJson(): List<String>

    /**
     * Events carrying one operation kind, ordered by HLC (causal order). The open path uses this
     * to fold just the library settings — the only slice of the folded state the read path needs —
     * without replaying every event ever recorded. Pass [JournalOp.SettingSet.WIRE] et al.
     */
    @Query(
        "SELECT * FROM metadata_events WHERE operation = :operation " +
            "ORDER BY hlcPhysical, hlcCounter, hlcDevice",
    )
    suspend fun eventsForOperation(operation: String): List<MetadataEventEntity>

    /** All events scoped to [documentId], ordered by HLC (causal order). */
    @Query(
        "SELECT * FROM metadata_events WHERE documentId = :documentId " +
            "ORDER BY hlcPhysical, hlcCounter, hlcDevice",
    )
    suspend fun eventsForDocument(documentId: String): List<MetadataEventEntity>

    /**
     * The most recent [limit] events scoped to [documentId], newest first. Bounded in SQL, for a
     * reader that reports a document's history to the assistant and must not load the whole list.
     */
    @Query(
        "SELECT * FROM metadata_events WHERE documentId = :documentId " +
            "ORDER BY hlcPhysical DESC, hlcCounter DESC, hlcDevice DESC LIMIT :limit",
    )
    suspend fun recentEventsForDocument(
        documentId: String,
        limit: Int,
    ): List<MetadataEventEntity>

    /** How many events are recorded against [documentId]; the history tool says what it left out. */
    @Query("SELECT COUNT(*) FROM metadata_events WHERE documentId = :documentId")
    suspend fun eventCountForDocument(documentId: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEvent(event: MetadataEventEntity): Long

    /** Keep [canonicalJson], a richer copy of the stored event, in its place ([insertNewEvents]). */
    @Query(
        "UPDATE metadata_events SET canonicalJson = :canonicalJson WHERE deviceId = :deviceId AND sequence = :sequence",
    )
    suspend fun replaceCanonicalJson(
        deviceId: String,
        sequence: Long,
        canonicalJson: String,
    )

    @Query("SELECT * FROM metadata_sources WHERE path = :path")
    suspend fun source(path: String): MetadataSourceEntity?

    @Query("SELECT * FROM metadata_sources ORDER BY path")
    suspend fun allSources(): List<MetadataSourceEntity>

    @Query("SELECT * FROM metadata_sources WHERE path IN (:paths)")
    suspend fun sourcesChunk(paths: List<String>): List<MetadataSourceEntity>

    /** The source rows at [paths] that exist, chunked under SQLite's bind-variable limit. */
    suspend fun sources(paths: List<String>): List<MetadataSourceEntity> = paths.chunkedBind { sourcesChunk(it) }

    @Upsert
    suspend fun upsertSource(source: MetadataSourceEntity)

    @Query("DELETE FROM metadata_sources WHERE path = :path")
    suspend fun deleteSource(path: String)

    /**
     * Drop the source at [path]: its row and its claim on its events, deleting those no other source
     * references. For a source gone from the folder whose events other sources hold, so the fold
     * stays as it was.
     */
    @Transaction
    suspend fun forgetSource(path: String) {
        replaceSourceEvents(path, emptyList())
        deleteSource(path)
    }

    @Query("DELETE FROM metadata_source_events WHERE sourcePath = :sourcePath")
    suspend fun deleteSourceEvents(sourcePath: String)

    /** Delete one event if no source references it any more. Both lookups are by key. */
    @Query(
        "DELETE FROM metadata_events WHERE deviceId = :deviceId AND sequence = :sequence AND NOT EXISTS (" +
            "SELECT 1 FROM metadata_source_events WHERE eventDeviceId = :deviceId AND eventSequence = :sequence)",
    )
    suspend fun deleteEventIfUnreferenced(
        deviceId: String,
        sequence: Long,
    )

    @Query("SELECT * FROM metadata_source_events WHERE sourcePath = :sourcePath")
    suspend fun sourceEvents(sourcePath: String): List<MetadataSourceEventEntity>

    @Query(
        "SELECT g.sourcePath AS sourcePath, g.eventDeviceId AS eventDeviceId, g.eventSequence AS eventSequence, " +
            "h.sourcePath AS holderPath FROM metadata_source_events g " +
            "LEFT JOIN metadata_source_events h ON h.eventDeviceId = g.eventDeviceId " +
            "AND h.eventSequence = g.eventSequence AND h.sourcePath != g.sourcePath " +
            "WHERE g.sourcePath IN (:paths)",
    )
    suspend fun eventHoldersChunk(paths: List<String>): List<EventHolder>

    /**
     * Each event of the sources at [paths], once for every other source that holds it too, and once
     * with no holder when none does; in one join per bind-limit slice.
     */
    suspend fun eventHolders(paths: List<String>): List<EventHolder> = paths.chunkedBind { eventHoldersChunk(it) }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSourceEvents(events: List<MetadataSourceEventEntity>)

    @Query("SELECT * FROM metadata_transaction_actors WHERE actorId = :actorId")
    suspend fun actor(actorId: String): MetadataTransactionActorEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertActor(actor: MetadataTransactionActorEntity)

    @Query("SELECT * FROM metadata_projection_state WHERE id = 1")
    suspend fun state(): MetadataProjectionStateEntity?

    @Upsert
    suspend fun upsertState(state: MetadataProjectionStateEntity)

    @Query("DELETE FROM metadata_source_events")
    suspend fun clearSourceEvents()

    @Query("DELETE FROM metadata_transaction_actors")
    suspend fun clearActors()

    @Query("DELETE FROM metadata_events")
    suspend fun clearEvents()

    @Query("DELETE FROM metadata_sources")
    suspend fun clearSources()

    @Transaction
    suspend fun clearAccumulator() {
        clearSourceEvents()
        clearActors()
        clearEvents()
        clearSources()
    }

    /**
     * Record [source] as applied with [events], with the [transactionActor] of a v2 object. Returns
     * what it changed in the event table: nothing when the source was already applied unchanged.
     * Idempotent: two overlapping snapshots share event identities harmlessly.
     */
    @Transaction
    suspend fun ingest(
        source: MetadataSourceEntity,
        events: List<MetadataEventEntity>,
        transactionActor: MetadataTransactionActorEntity? = null,
    ): IngestedEvents {
        val existing = source(source.path)
        if (existing?.fingerprint == source.fingerprint && existing.status == SourceStatus.APPLIED) {
            return IngestedEvents.NONE
        }
        if (transactionActor != null) {
            validateActor(actor(transactionActor.actorId), transactionActor)
            insertActor(transactionActor)
        }
        val ingested = insertNewEvents(events)
        replaceSourceEvents(source.path, events)
        upsertSource(source.copy(status = SourceStatus.APPLIED))
        return ingested
    }

    /**
     * Insert those of [events] the table does not hold yet, after checking that none collides with
     * an event it does hold, and keep the richer copy of one it holds ([keptCopy]).
     */
    @Transaction
    suspend fun insertNewEvents(events: List<MetadataEventEntity>): IngestedEvents {
        val inserted = ArrayList<MetadataEventEntity>()
        var enriched = false
        for (incoming in events) {
            val stored = event(incoming.deviceId, incoming.sequence)
            val kept = stored?.let { keptCopy(it, incoming) }
            validateHlc(eventAtHlc(incoming.hlcPhysical, incoming.hlcCounter, incoming.hlcDevice), incoming)
            if (stored == null) {
                if (insertEvent(incoming) != IGNORED) inserted += incoming
            } else if (kept != stored.canonicalJson) {
                replaceCanonicalJson(incoming.deviceId, incoming.sequence, incoming.canonicalJson)
                enriched = true
            }
        }
        return IngestedEvents(inserted, enriched)
    }

    /**
     * Point the source at [path] to [events], and drop the events it referenced before that no
     * source references any more. Only a source read again with other contents has such events, which
     * content-addressed sources rule out, so the cleanup looks at those alone and a commit never walks
     * the event table.
     */
    @Transaction
    suspend fun replaceSourceEvents(
        path: String,
        events: List<MetadataEventEntity>,
    ) {
        val previous = sourceEvents(path)
        deleteSourceEvents(path)
        insertSourceEvents(events.map { MetadataSourceEventEntity(path, it.deviceId, it.sequence) })
        if (previous.isEmpty()) return
        val kept = events.mapTo(HashSet()) { it.deviceId to it.sequence }
        for (ref in previous) {
            if ((ref.eventDeviceId to ref.eventSequence) !in kept) {
                deleteEventIfUnreferenced(ref.eventDeviceId, ref.eventSequence)
            }
        }
    }

    companion object {
        /** What [insertEvent] returns for an event the table already holds. */
        private const val IGNORED = -1L
    }
}
