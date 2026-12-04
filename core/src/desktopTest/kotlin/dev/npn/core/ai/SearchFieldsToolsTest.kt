package dev.npn.core.ai

import dev.npn.core.db.DocumentFieldEntity
import dev.npn.core.db.TempIndexDb
import dev.npn.core.db.documentEntity
import dev.npn.core.model.FieldDef
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.FieldType
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Integration tests for the AI field-search tools ([LibraryAiTools.ListFieldsTool],
 * [LibraryAiTools.SearchFieldsTool], [LibraryAiTools.GetDocumentTool]) against the real
 * Room + bundled-SQLite index.
 */
class SearchFieldsToolsTest {
    private val temp = TempIndexDb("npn-ai-fields-test")
    private val db = temp.db

    @AfterTest
    fun teardown() = temp.close()

    /** The seed field registry (title, correspondent, docType, docDate, notes) every tool reads. */
    private val registry = FieldKeys.seedDefinitions()

    private val searchTool: LibraryAiTools.SearchFieldsTool
        get() = LibraryAiTools.SearchFieldsTool(db.documentDao(), db.documentFieldDao(), registry)

    private val getTool: LibraryAiTools.GetDocumentTool
        get() = LibraryAiTools.GetDocumentTool(db.documentDao(), db.tagDao(), db.documentFieldDao(), registry)

    private val listTool: LibraryAiTools.ListFieldsTool
        get() = LibraryAiTools.ListFieldsTool(db.documentFieldDao(), registry)

    private suspend fun seed() {
        db.documentDao().upsertAll(
            listOf(
                documentEntity(
                    "a".repeat(64),
                    title = "Q3 Report",
                    correspondent = "ACME Corp",
                    docType = "report",
                    docDate = "2026-07-15",
                ),
                documentEntity("b".repeat(64), relPath = "b.pdf", correspondent = "Example BV"),
                documentEntity("c".repeat(64), relPath = "c.pdf", trashed = true),
                documentEntity("d".repeat(64), relPath = "d.pdf", deleted = true),
            ),
        )
        // document_fields is the authoritative projection of every value, well-known ones
        // included, so a field search reads it rather than the typed document columns.
        db.documentFieldDao().upsertAll(
            listOf(
                DocumentFieldEntity("a".repeat(64), "title", "Q3 Report"),
                DocumentFieldEntity("a".repeat(64), "correspondent", "ACME Corp"),
                DocumentFieldEntity("a".repeat(64), "docType", "report"),
                DocumentFieldEntity("a".repeat(64), "docDate", "2026-07-15"),
                DocumentFieldEntity("a".repeat(64), "amount", "EUR 42.50"),
                DocumentFieldEntity("a".repeat(64), "ref", "INV-2026-001"),
                DocumentFieldEntity("b".repeat(64), "correspondent", "Example BV"),
                DocumentFieldEntity("b".repeat(64), "amount", "17.00"),
            ),
        )
    }

    @Test
    fun listFieldsShowsDefaultFieldsAndCustomKeysWithCounts() =
        runTest {
            seed()
            val out = listTool.execute(LibraryAiTools.ListFieldsTool.Args())
            // Every registered (seed) field is advertised with its key, label and type.
            out shouldContain "Registered fields (key · label · type · documents with a value):"
            out shouldContain "title · title · text"
            out shouldContain "docDate · docDate · date"
            // Keys carried by documents but not yet defined are surfaced with their counts.
            out shouldContain "Keys in use without a definition:"
            out shouldContain "amount (2 docs)"
            out shouldContain "ref (1 docs)"
            // The document columns searchable like fields stay advertised.
            out shouldContain "Also searchable: fileName"
            out shouldContain "path"
            out shouldContain "ocrEngine"
        }

    @Test
    fun listFieldsReportsNoOrphanKeysWhenEmpty() =
        runTest {
            val out = listTool.execute(LibraryAiTools.ListFieldsTool.Args())
            // No documents carry any field values, so there are no undefined keys in use.
            out shouldNotContain "Keys in use without a definition:"
            // The registry itself is still advertised.
            out shouldContain "Registered fields (key · label · type · documents with a value):"
        }

    @Test
    fun searchFieldsFindsDocumentsByFieldAndValue() =
        runTest {
            seed()
            val a = "a".repeat(64)
            val b = "b".repeat(64)
            val c = "c".repeat(64)
            val cases =
                listOf(
                    "a default field matches a case-insensitive substring" to
                        FieldSearch(
                            SearchArgs("correspondent", "acme"),
                            listOf("[doc:$a]", "field=\"correspondent=ACME Corp\""),
                            b,
                        ),
                    "a default field matches a partial date" to
                        FieldSearch(
                            SearchArgs("docDate", "2026-07"),
                            listOf("[doc:$a]", "field=\"docDate=2026-07-15\""),
                        ),
                    "a custom field by key and value" to
                        FieldSearch(SearchArgs("amount", "42"), listOf("[doc:$a]", "field=\"amount=EUR 42.50\""), b),
                    "any field finds flexible field values" to
                        FieldSearch(SearchArgs("any", "INV-2026"), listOf("[doc:$a]", "field=\"ref=INV-2026-001\"")),
                    "any field is the default when the field is omitted" to
                        FieldSearch(SearchArgs(value = "17.00"), listOf("[doc:$b]", "field=\"amount=17.00\"")),
                    // Doc "c" is trashed; nothing matches across default fields.
                    "trashed and deleted documents are excluded" to
                        FieldSearch(SearchArgs("any", c), listOf("No documents"), "[doc:$c]"),
                    // An unknown key finds nothing and steers the model to list_fields to learn the keys.
                    "an unknown field points at list_fields" to
                        FieldSearch(
                            SearchArgs("nonexistent", "x"),
                            listOf(
                                "No documents have a \"nonexistent\" value containing \"x\".",
                                "Call list_fields to see the field keys in use.",
                            ),
                        ),
                    "presence of a default field" to
                        FieldSearch(SearchArgs("correspondent"), listOf("[doc:$a]", "[doc:$b]")),
                )
            searchTool.answers(cases)
        }

    @Test
    fun searchCustomFieldIsCaseInsensitiveOnKeyAndValue() =
        runTest {
            seed()
            val tool = searchTool
            val out = tool.execute(SearchArgs(field = "AMOUNT", value = "eur"))
            out shouldContain "[doc:${"a".repeat(64)}]"
            out shouldContain "field=\"amount=EUR 42.50\""
            // The other direction too: an undefined key keeps whatever casing its row was written
            // with, so the lowercased fallback in normalizeField still has to find it.
            db.documentFieldDao().upsertAll(
                listOf(DocumentFieldEntity("a".repeat(64), "Vendor", "ACME Corp")),
            )
            val stored = tool.execute(SearchArgs(field = "vendor"))
            stored shouldContain "[doc:${"a".repeat(64)}]"
            stored shouldContain "field=\"Vendor=ACME Corp\""
        }

    @Test
    fun searchFieldPresenceFindsDocumentsWithTheField() =
        runTest {
            seed()
            val tool = searchTool
            val out = tool.execute(SearchArgs(field = "test2"))
            out shouldContain "No documents have a \"test2\" field."

            db.documentFieldDao().upsertAll(
                listOf(DocumentFieldEntity("a".repeat(64), "test2", "whatever")),
            )
            val found = tool.execute(SearchArgs(field = "test2"))
            found shouldContain "[doc:${"a".repeat(64)}]"
            found shouldContain "field=\"test2=whatever\""
        }

    @Test
    fun searchAnyFieldWithoutValueIsAnError() =
        runTest {
            val tool = searchTool
            tool
                .execute(SearchArgs(field = "any"))
                .shouldContain("specify a field")
        }

    @Test
    fun getDocumentIncludesCustomFields() =
        runTest {
            seed()
            val tool = getTool
            val out = tool.execute(LibraryAiTools.GetDocumentTool.Args(docId = "a".repeat(64)))
            // Every field prints as "<key>: <value>" in registry order, then undefined keys.
            out shouldContain "correspondent: ACME Corp"
            out shouldContain "amount: EUR 42.50"
            out shouldContain "ref: INV-2026-001"
        }

    @Test
    fun searchNumberFieldRangeComparesNumerically() =
        runTest {
            // A NUMBER field sorts by its numeric shadow, not lexically: "10" must count as above
            // "9" even though the strings compare the other way. from="10" keeps only the 10 doc.
            val nineDoc = "a".repeat(64)
            val tenDoc = "b".repeat(64)
            db.documentDao().upsertAll(listOf(documentEntity(nineDoc), documentEntity(tenDoc, relPath = "b.pdf")))
            db.documentFieldDao().upsertAll(
                listOf(
                    DocumentFieldEntity(nineDoc, "amount", "9", numValue = 9.0),
                    DocumentFieldEntity(tenDoc, "amount", "10", numValue = 10.0),
                ),
            )
            val amountRegistry =
                FieldKeys.seedDefinitions() +
                    FieldDef(
                        key = "amount",
                        label = "Amount",
                        type = FieldType.NUMBER,
                        showByDefault = false,
                        aiEnabled = false,
                        position = 5,
                    )
            val tool = LibraryAiTools.SearchFieldsTool(db.documentDao(), db.documentFieldDao(), amountRegistry)
            val out = tool.execute(SearchArgs(field = "amount", from = "10"))
            out shouldContain "[doc:$tenDoc]"
            out shouldNotContain nineDoc
        }

    @Test
    fun docLineRendersMatchedField() {
        val id = "a".repeat(64)
        val line =
            LibraryAiTools.docLine(
                documentEntity(id, correspondent = "ACME Corp"),
                field = "amount" to "EUR 42.50",
            )
        line shouldContain "[doc:$id]"
        line shouldContain "field=\"amount=EUR 42.50\""
    }
}
