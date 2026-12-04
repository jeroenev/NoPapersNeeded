package dev.npn.core.db

import dev.npn.core.app.DocumentRepositoryImpl
import dev.npn.core.model.FieldKeys
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test

/** FTS5 over the bundled SQLite driver: matching, snippets, prefixes, and what writes each column. */
class FtsDaoTest {
    private val temp = TempIndexDb("npn-db-test")
    private val db = temp.db
    private val fts = db.ftsDao()
    private val a = "a".repeat(64)

    @AfterTest
    fun teardown() = temp.close()

    /** [id]'s FTS row: OCR text [content] (none when null) and the metadata columns. */
    private fun row(
        id: String,
        content: String?,
        fileName: String = "doc.pdf",
        tags: List<String> = emptyList(),
        fields: Map<String, String> = emptyMap(),
    ) = FtsRows.row(id, fileName, tags, fields, content)

    private val electricityFields =
        mapOf(
            FieldKeys.TITLE to "Electricity invoice",
            FieldKeys.CORRESPONDENT to "acme",
            FieldKeys.DOC_TYPE to "invoice",
        )

    @Test
    fun ftsMatchReturnsRightDocIds() =
        runTest {
            val b = "b".repeat(64)
            fts.upsertContent(
                row(a, "total amount due for electricity usage", "invoice.pdf", listOf("utilities"), electricityFields),
            )
            fts.upsertContent(
                row(
                    b,
                    "boil water add pasta and salt",
                    "recipe.pdf",
                    listOf("cooking"),
                    mapOf(FieldKeys.TITLE to "Pasta recipe", FieldKeys.DOC_TYPE to "note"),
                ),
            )
            fts.searchDocIds("electricity") shouldContainExactly listOf(a)
            fts.searchDocIds("pasta") shouldContainExactly listOf(b)
        }

    @Test
    fun ftsIndexesNotesSeparatelyFromOcrContent() =
        runTest {
            val id = "n".repeat(64)
            fts.upsertContent(row(id, "ocr aardvark", fields = mapOf(FieldKeys.NOTES to "note buffalo")))

            fts.searchDocIds("aardvark") shouldContainExactly listOf(id)
            fts.searchDocIds("buffalo") shouldContainExactly listOf(id)
            fts.contentForDoc(id) shouldBe "ocr aardvark"

            // The fold's write replaces the metadata columns and leaves the OCR text alone.
            fts.upsertMetadata(listOf(row(id, null, "renamed.pdf", fields = mapOf(FieldKeys.NOTES to "note condor"))))
            fts.searchDocIds("aardvark") shouldContainExactly listOf(id)
            fts.contentForDoc(id) shouldBe "ocr aardvark"
            fts.searchDocIds("buffalo") shouldBe emptyList()
            fts.searchDocIds("condor") shouldContainExactly listOf(id)
        }

    @Test
    fun ftsSnippetHighlightsFragment() =
        runTest {
            fts.upsertContent(
                row(
                    a,
                    "the total amount due for your electricity usage this month",
                    "invoice.pdf",
                    listOf("utilities"),
                    electricityFields,
                ),
            )
            fts.search("electricity") shouldContainExactly listOf(a)
            val snippet = fts.snippetsFor("electricity", listOf(a)).getValue(a)
            snippet.orEmpty().lowercase() shouldContain "\u0001electricity\u0002"
        }

    /** Snippets come only for the documents asked about, and only for those the query matches. */
    @Test
    fun snippetsAreBuiltForTheDocumentsAskedAbout() =
        runTest {
            for ((id, text) in listOf("a" to "electricity bill", "b" to "electricity meter", "c" to "water bill")) {
                fts.upsertContent(row(id.repeat(64), text, "$id.pdf"))
            }

            fts.search("electricity") shouldContainExactlyInAnyOrder listOf(a, "b".repeat(64))
            fts.snippetsFor("electricity", listOf("b".repeat(64), "c".repeat(64))).keys shouldBe setOf("b".repeat(64))
        }

    @Test
    fun ftsPrefixSearch() =
        runTest {
            fts.upsertContent(row(a, "electrification of the grid", fields = mapOf(FieldKeys.TITLE to "title")))
            fts.searchDocIds("electr*") shouldContainExactly listOf(a)
            fts.searchDocIds("electr").shouldBe(emptyList()) // no prefix operator, no exact token match
        }

    @Test
    fun ftsPrefixRowsProvideAutocompleteSource() =
        runTest {
            val fields = mapOf(FieldKeys.TITLE to "Annual invoice")
            fts.upsertContent(row(a, "electricity total", "invoice.pdf", fields = fields))
            fts.rowsForPrefix("\"invo\"*", 5).map { it.docId } shouldContainExactly listOf(a)
            fts.rowsForPrefix("\"absent\"*", 5) shouldBe emptyList()
        }

    @Test
    fun repositorySuggestionsCombineAndEscapeSources() =
        runTest {
            db.documentDao().upsertAll(
                listOf(documentEntity(a, correspondent = "Invoice Corp", docType = "Invoice type")),
            )
            // Field suggestions come from every registered TEXT field's rows, not the cache columns.
            db.fieldDefDao().replaceAll(FieldKeys.seedDefinitions())
            db.documentFieldDao().replaceForDocs(
                mapOf(
                    a to
                        listOf(
                            DocumentFieldEntity(a, FieldKeys.CORRESPONDENT, "Invoice Corp"),
                            DocumentFieldEntity(a, FieldKeys.DOC_TYPE, "Invoice type"),
                        ),
                ),
            )
            db.tagDao().upsertAll(listOf(TagEntity("Invoice tag")))
            val fields = mapOf(FieldKeys.TITLE to "Invoice title")
            fts.upsertContent(row(a, "invoiced amount", "document.pdf", fields = fields))

            val suggestions = DocumentRepositoryImpl(db).searchSuggestions("invo", 8)
            suggestions shouldContainExactly
                listOf(
                    "Invoice",
                    "Invoice tag",
                    // Field sources interleave in registry order: correspondent before docType.
                    "Invoice Corp",
                    "Invoice type",
                    "invoiced",
                )
            DocumentRepositoryImpl(db).searchSuggestions("%_", 8) shouldBe emptyList()
        }

    @Test
    fun ftsContentWriteReplacesOnlyTheText() =
        runTest {
            fts.upsertContent(row(a, "aardvark content", fields = mapOf(FieldKeys.TITLE to "tapir")))
            fts.searchDocIds("aardvark") shouldContainExactly listOf(a)
            // Re-index the same docId with new content: the old term must no longer match, there
            // must be no duplicate row for the new term, and the metadata columns stay the fold's.
            fts.upsertContent(row(a, "buffalo content", fields = mapOf(FieldKeys.TITLE to "ignored")))
            fts.searchDocIds("aardvark") shouldBe emptyList()
            fts.searchDocIds("buffalo") shouldContainExactly listOf(a)
            fts.searchDocIds("tapir") shouldContainExactly listOf(a)
            fts.searchDocIds("ignored") shouldBe emptyList()
        }

    @Test
    fun ftsSearchAcrossTagsAndCorrespondent() =
        runTest {
            val fields =
                mapOf(FieldKeys.TITLE to "title", FieldKeys.CORRESPONDENT to "cityhall", FieldKeys.DOC_TYPE to "letter")
            fts.upsertContent(row(a, "body text", tags = listOf("taxes", "finance"), fields = fields))
            fts.searchDocIds("taxes") shouldContainExactly listOf(a)
            fts.searchDocIds("cityhall") shouldContainExactly listOf(a)
            fts.searchDocIds("letter") shouldContainExactly listOf(a)
        }
}
