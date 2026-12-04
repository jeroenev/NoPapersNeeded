package dev.npn.core.db

import androidx.sqlite.execSQL
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** v24 -> v25 adds `field_defs.perDocument`; the registry comes through the upgrade unset. */
class PerDocumentColumnMigrationTest {
    @Test
    fun existingDefinitionsKeepTheirRowsAndReadAsNotPerDocument() =
        runTest {
            openedFromSchema(
                version = 24,
                open = ::npnDatabase,
                seed = { connection ->
                    connection.execSQL(
                        "INSERT INTO field_defs (fieldKey, label, type, showByDefault, aiEnabled, position, hint) " +
                            "VALUES ('title', 'Title', 'text', 1, 1, 0, NULL)",
                    )
                },
            ) { db ->
                // A destructive fallback would have emptied the table.
                val title =
                    db
                        .fieldDefDao()
                        .all()
                        .firstOrNull { it.fieldKey == "title" }
                        ?.toFieldDef()
                title?.label shouldBe "Title"
                title?.perDocument shouldBe false
            }
        }
}
