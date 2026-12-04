package dev.npn.core.db

import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class FtsQueryTest {
    @Test
    fun prefixSuggestionRowsDoNotReturnWholeDocumentText() =
        runTest {
            TempIndexDb("npn-fts-query-test").use { temp ->
                val db = temp.db
                val largeText = "invoice " + "payload ".repeat(20_000)
                db.ftsDao().upsertContent(
                    FtsRows.row("doc", "invoice.pdf", emptyList(), mapOf("notes" to largeText), largeText),
                )

                val row = db.ftsDao().rowsForPrefix("\"inv\"*", 8).single()

                row.content.orEmpty().length shouldBeLessThan 1_000
                row.fields.orEmpty().length shouldBeLessThan 1_000
            }
        }

    /** What [FtsQuery.sanitize] makes of what was typed into the search box: one row per rule. */
    @Test
    fun sanitizeQuotesEachTokenAndStarsTheLast() {
        listOf(
            Triple("single token gets quoted and starred", "invoice", "\"invoice\"*"),
            Triple("trailing star added to last token only", "tax invoice 2026", "\"tax\" \"invoice\" \"2026\"*"),
            Triple("embedded double quotes stripped", "in\"voice", "\"invoice\"*"),
            Triple("NUL characters cannot break the match expression", "inv\u0000oice", "\"invoice\"*"),
            Triple("whitespace collapsed", "  tax    invoice  ", "\"tax\" \"invoice\"*"),
            Triple("empty input returns an empty quoted string", "", "\"\""),
            Triple("blank input returns an empty quoted string", "   ", "\"\""),
        ).forEach { (name, input, expected) -> withClue(name) { FtsQuery.sanitize(input) shouldBe expected } }
    }
}
