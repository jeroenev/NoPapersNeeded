package dev.npn.core.db

import androidx.sqlite.execSQL
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** v26 -> v27 drops `metadata_superseded`; the rest of the accumulator comes through the upgrade. */
class SupersededTableMigrationTest {
    @Test
    fun theAccumulatorKeepsItsRowsWithoutTheSupersessionTable() =
        runTest {
            openedFromSchema(
                version = 26,
                open = ::npnDatabase,
                seed = { connection ->
                    connection.execSQL(
                        "INSERT INTO metadata_transaction_actors (actorId, objectHash) VALUES ('actor', 'hash')",
                    )
                    connection.execSQL(
                        "INSERT INTO metadata_superseded (snapshotPath, supersededHash) VALUES ('snapshot', 'hash')",
                    )
                },
            ) { db ->
                // A destructive fallback would have emptied the table.
                db.metadataProjectionDao().actor("actor") shouldBe MetadataTransactionActorEntity("actor", "hash")
            }
        }
}
