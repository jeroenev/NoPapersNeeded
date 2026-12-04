package dev.npn.core.app

import dev.npn.core.db.BIND_CHUNK
import dev.npn.core.db.StatementLog
import dev.npn.core.db.TempIndexDb
import dev.npn.core.db.documentEntity
import dev.npn.core.db.queryPlan
import dev.npn.core.index.IndexRig
import dev.npn.core.index.rowAtPath
import dev.npn.core.model.FieldDef
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.FieldType
import dev.npn.core.model.ReviewMode
import dev.npn.core.ocr.FakeOcrEngine
import dev.npn.core.ocr.OcrEngineSelector
import dev.npn.core.ocr.OcrPipeline
import dev.npn.core.pdf.PdfBoxEngine
import dev.npn.core.pdf.PdfFixtures
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.Test

class DocumentFilterTest {
    private fun ids(items: List<DocListItem>) = items.map { it.doc.docId }

    @Test
    fun tagFilters() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.writePdf("c.pdf", PdfFixtures.embeddedTextPdf("charlie"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")
            val c = rig.fs.sha256("c.pdf")

            rig.session.meta.addTag(listOf(a, b), "x")
            rig.session.meta.addTag(listOf(b, c), "y")

            val repo = DocumentRepositoryImpl(rig.db)
            // tagsAll [x] -> a, b
            ids(repo.observeDocuments(LibraryFilter(tagsAll = listOf("x")), LibrarySort()).first())
                .shouldContainExactlyInAnyOrder(listOf(a, b))
            // tagsAll [x, y] -> b
            ids(repo.observeDocuments(LibraryFilter(tagsAll = listOf("x", "y")), LibrarySort()).first())
                .shouldContainExactlyInAnyOrder(listOf(b))
            // tagsAny [x, y] -> a, b, c
            ids(repo.observeDocuments(LibraryFilter(tagsAny = listOf("x", "y")), LibrarySort()).first())
                .shouldContainExactlyInAnyOrder(listOf(a, b, c))
            // tagsNone [x] -> c
            ids(repo.observeDocuments(LibraryFilter(tagsNone = listOf("x")), LibrarySort()).first())
                .shouldContainExactlyInAnyOrder(listOf(c))
        }

    @Test
    fun liveDocumentsReadsTheLiveOnesAmongTheIdsWithTheirTags() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.writePdf("c.pdf", PdfFixtures.embeddedTextPdf("charlie"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")
            val c = rig.fs.sha256("c.pdf")
            rig.session.meta.addTag(listOf(a), "x")
            rig.session.docLifecycle.trashDoc(b)

            val live = DocumentRepositoryImpl(rig.db).liveDocuments(listOf(a, b, a, "f".repeat(64)))

            ids(live) shouldContainExactly listOf(a)
            live.single().tags shouldContainExactly listOf("x")
            ids(DocumentRepositoryImpl(rig.db).liveDocuments(listOf(c))) shouldContainExactly listOf(c)
        }

    @Test
    fun reviewedAndUntaggedAndFolder() =
        appSessionTest { rig ->
            rig.writePdf("inbox/a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("filed/b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.session.rescan()
            val a = rig.fs.sha256("inbox/a.pdf")
            val b = rig.fs.sha256("filed/b.pdf")

            rig.session.meta.setReviewed(listOf(b), true)
            rig.session.meta.addTag(listOf(b), "t")

            val repo = DocumentRepositoryImpl(rig.db)
            ids(repo.observeDocuments(LibraryFilter(reviewed = true), LibrarySort()).first())
                .shouldContainExactly(listOf(b))
            ids(repo.observeDocuments(LibraryFilter(reviewed = false), LibrarySort()).first())
                .shouldContainExactly(listOf(a))
            ids(repo.observeDocuments(LibraryFilter(untaggedOnly = true), LibrarySort()).first())
                .shouldContainExactly(listOf(a))
            ids(repo.observeDocuments(LibraryFilter(folder = "inbox"), LibrarySort()).first())
                .shouldContainExactly(listOf(a))
            // UNTAGGED_ONLY review count = untagged docs (only a), what its review filter lists.
            repo.observeReviewQueueCount(ReviewMode.UNTAGGED_ONLY).first() shouldBe 1
            ids(repo.observeDocuments(ReviewMode.UNTAGGED_ONLY.reviewQueueFilter(), LibrarySort()).first())
                .shouldContainExactly(listOf(a))
        }

    @Test
    fun unreviewedOrUntaggedCoversInboxWorkflowReview() =
        appSessionTest { rig ->
            // a: reviewed + untagged  -> review (untagged)
            // b: unreviewed + tagged  -> review (unreviewed)
            // c: reviewed + tagged    -> not review
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.writePdf("c.pdf", PdfFixtures.embeddedTextPdf("charlie"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")
            val c = rig.fs.sha256("c.pdf")

            rig.session.meta.setReviewed(listOf(a, c), true)
            rig.session.meta.addTag(listOf(b, c), "t")

            val repo = DocumentRepositoryImpl(rig.db)
            ids(repo.observeDocuments(LibraryFilter(unreviewedOrUntagged = true), LibrarySort()).first())
                .shouldContainExactlyInAnyOrder(listOf(a, b))
            repo.observeReviewQueueCount(ReviewMode.INBOX_WORKFLOW).first() shouldBe 2
            ids(repo.observeDocuments(ReviewMode.INBOX_WORKFLOW.reviewQueueFilter(), LibrarySort()).first())
                .shouldContainExactlyInAnyOrder(listOf(a, b))
        }

    @Test
    fun docDateRangeFilter() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")

            rig.session.meta.setField(a, FieldKeys.DOC_DATE, "2026-01-15")
            rig.session.meta.setField(b, FieldKeys.DOC_DATE, "2026-06-20")

            val repo = DocumentRepositoryImpl(rig.db)
            ids(
                repo
                    .observeDocuments(
                        LibraryFilter(
                            fieldRanges =
                                mapOf(FieldKeys.DOC_DATE to FieldRange("2026-03-01", "2026-12-31")),
                        ),
                        LibrarySort(),
                    ).first(),
            ).shouldContainExactly(listOf(b))
        }

    @Test
    fun missingAnySelectsDocumentsLackingAnyOfTheGivenFields() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.writePdf("c.pdf", PdfFixtures.embeddedTextPdf("charlie"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")
            val c = rig.fs.sha256("c.pdf")

            // a: complete. b: has a date but no correspondent. c: has neither.
            rig.session.meta.setField(listOf(a), FieldKeys.CORRESPONDENT, "Acme")
            rig.session.meta.setField(a, FieldKeys.DOC_DATE, "2026-01-15")
            rig.session.meta.setField(b, FieldKeys.DOC_DATE, "2026-02-20")

            val repo = DocumentRepositoryImpl(rig.db)
            ids(
                repo
                    .observeDocuments(
                        LibraryFilter(missingFields = listOf(FieldKeys.CORRESPONDENT)),
                        LibrarySort(),
                    ).first(),
            ).shouldContainExactlyInAnyOrder(listOf(b, c))
            ids(
                repo
                    .observeDocuments(
                        LibraryFilter(missingFields = listOf(FieldKeys.DOC_DATE)),
                        LibrarySort(),
                    ).first(),
            ).shouldContainExactly(listOf(c))
            // OR-ed, not AND-ed: b misses only the correspondent, c misses both.
            ids(
                repo
                    .observeDocuments(
                        LibraryFilter(missingFields = listOf(FieldKeys.CORRESPONDENT, FieldKeys.DOC_DATE)),
                        LibrarySort(),
                    ).first(),
            ).shouldContainExactlyInAnyOrder(listOf(b, c))
            // Combines (AND) with the rest of the filter.
            repo
                .observeDocuments(
                    LibraryFilter(missingFields = listOf(FieldKeys.CORRESPONDENT), untaggedOnly = true),
                    LibrarySort(),
                ).first()
                .size shouldBe 2
        }

    @Test
    fun fieldEqualsMatchesACustomFieldKey() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")

            rig.session.meta.setField(a, "vendor", "Acme")
            rig.session.meta.setField(b, "vendor", "Globex")

            val repo = DocumentRepositoryImpl(rig.db)
            ids(
                repo
                    .observeDocuments(
                        LibraryFilter(fieldEquals = mapOf("vendor" to "Acme")),
                        LibrarySort(),
                    ).first(),
            ).shouldContainExactly(listOf(a))
        }

    @Test
    fun theTrashShowsItsDocumentsFieldsAndTags() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            rig.session.meta.setField(a, "vendor", "Acme")
            rig.session.meta.addTag(listOf(a), "x")
            rig.session.docLifecycle.trashDoc(a)

            val trashed = DocumentRepositoryImpl(rig.db).observeTrashed().first().single()

            trashed.doc.fields["vendor"] shouldBe "Acme"
            trashed.tags shouldContainExactly listOf("x")
        }

    @Test
    fun idsByPrefixTakeThePrefixAsTextNotAsAPattern() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val repo = DocumentRepositoryImpl(rig.db)

            repo.docIdsWithPrefix(a.take(8), 5) shouldContainExactly listOf(a)
            repo.docIdsWithPrefix(a, 5) shouldContainExactly listOf(a)
            repo.docIdsWithPrefix("%", 5) shouldContainExactly emptyList()
            repo.docIdsWithPrefix("_" + a.drop(1), 5) shouldContainExactly emptyList()
            repo.docIdsWithPrefix(a, 0) shouldContainExactly emptyList()
            // A negative limit asks for nothing, not for SQLite's "no limit".
            repo.docIdsWithPrefix(a, -1) shouldContainExactly emptyList()
            repo.docIdsWithPrefix("", 5) shouldContainExactly listOf(a)
        }

    @Test
    fun aPrefixEndingInTheHighestDigitTakesInItsIdsAndNoOthers() =
        runTest {
            TempIndexDb("npn-prefix").use { temp ->
                val ids = listOf("abe", "abf", "abff", "ac0", "b").map { it + "0".repeat(64 - it.length) }
                temp.db.documentDao().upsertAll(ids.map { documentEntity(it) })
                val repo = DocumentRepositoryImpl(temp.db)

                repo.docIdsWithPrefix("abf", 10) shouldContainExactly listOf(ids[1], ids[2])
                repo.docIdsWithPrefix("abff", 10) shouldContainExactly listOf(ids[2])
                repo.docIdsWithPrefix("ab", 10) shouldContainExactly ids.take(3)
                repo.docIdsWithPrefix("f", 10) shouldContainExactly emptyList()
            }
        }

    @Test
    fun fieldRangeOnANumberFieldComparesNumericallyNotLexicographically() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")

            // Register "amount" as a NUMBER so its values carry a numeric shadow (numValue).
            rig.session.fieldRegistry.fields
                .first { it.isNotEmpty() }
            rig.session.fieldRegistry.upsert(
                FieldDef(
                    key = "amount",
                    label = "Amount",
                    type = FieldType.NUMBER,
                    showByDefault = false,
                    aiEnabled = false,
                    position = -1,
                ),
            )
            rig.session.meta.setField(a, "amount", "9")
            rig.session.meta.setField(b, "amount", "10")

            val repo = DocumentRepositoryImpl(rig.db)
            // A range from "10" upward must exclude "9". Lexicographically "9" > "10", so a
            // string comparison would wrongly keep a; numeric comparison keeps only b.
            ids(
                repo
                    .observeDocuments(
                        LibraryFilter(fieldRanges = mapOf("amount" to FieldRange(from = "10"))),
                        LibrarySort(),
                    ).first(),
            ).shouldContainExactly(listOf(b))
        }

    @Test
    fun sortByNumberFieldOrdersNumericallyWithMissingLast() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.writePdf("c.pdf", PdfFixtures.embeddedTextPdf("charlie"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")
            val c = rig.fs.sha256("c.pdf")

            rig.session.fieldRegistry.fields
                .first { it.isNotEmpty() }
            rig.session.fieldRegistry.upsert(
                FieldDef(
                    key = "amount",
                    label = "Amount",
                    type = FieldType.NUMBER,
                    showByDefault = false,
                    aiEnabled = false,
                    position = -1,
                ),
            )
            // a=9, b=10, c has no amount. Numeric asc order is 9, 10; c (missing) sorts last.
            rig.session.meta.setField(a, "amount", "9")
            rig.session.meta.setField(b, "amount", "10")

            val repo = DocumentRepositoryImpl(rig.db)
            ids(
                repo
                    .observeDocuments(
                        LibraryFilter(),
                        LibrarySort(SortField.Field("amount"), ascending = true),
                    ).first(),
            ).shouldContainExactly(listOf(a, b, c))
        }

    @Test
    fun missingFieldsSelectsDocumentsLackingACustomKey() =
        appSessionTest { rig ->
            rig.writePdf("a.pdf", PdfFixtures.embeddedTextPdf("alpha"))
            rig.writePdf("b.pdf", PdfFixtures.embeddedTextPdf("bravo"))
            rig.session.rescan()
            val a = rig.fs.sha256("a.pdf")
            val b = rig.fs.sha256("b.pdf")

            // Only a carries the custom key; b lacks it.
            rig.session.meta.setField(a, "vendor", "Acme")

            val repo = DocumentRepositoryImpl(rig.db)
            ids(
                repo
                    .observeDocuments(
                        LibraryFilter(missingFields = listOf("vendor")),
                        LibrarySort(),
                    ).first(),
            ).shouldContainExactly(listOf(b))
        }

    @Test
    fun sortByNameAscAndCreatedDesc() =
        appSessionTest { rig ->
            rig.clock.now = 400 * DAY
            listOf("charlie.pdf", "alpha.pdf", "bravo.pdf").forEachIndexed { i, name ->
                rig.writePdf(name, PdfFixtures.embeddedTextPdf(name))
                Files.setLastModifiedTime(rig.libRoot.resolve(name), FileTime.fromMillis((i + 1) * DAY))
            }
            rig.session.rescan()

            val repo = DocumentRepositoryImpl(rig.db)
            val byName =
                repo
                    .observeDocuments(
                        LibraryFilter(),
                        LibrarySort(SortField.Name, ascending = true),
                    ).first()
                    .map { it.doc.fileName }
            byName shouldContainExactly listOf("alpha.pdf", "bravo.pdf", "charlie.pdf")

            // No creation date read yet: each sorts by its file's mtime, newest first.
            val byCreatedDesc =
                repo
                    .observeDocuments(
                        LibraryFilter(),
                        LibrarySort(SortField.Created, ascending = false),
                    ).first()
                    .map { it.doc.fileName }
            byCreatedDesc shouldContainExactly listOf("bravo.pdf", "alpha.pdf", "charlie.pdf")
        }

    /**
     * A creation date read from the PDF outranks the file's mtime, a row without one sorts by its
     * mtime meanwhile, and ties fall to the name; so flipping the direction reverses the whole list,
     * the documents one scan found together included.
     */
    @Test
    fun theCreationDateOrdersTheListAndTheOrderReversesWithTheDirection() =
        appSessionTest { rig ->
            rig.clock.now = 400 * DAY
            val names = listOf("delta.pdf", "alpha.pdf", "charlie.pdf", "bravo.pdf", "echo.pdf")
            names.forEach { name ->
                rig.writePdf(name, PdfFixtures.embeddedTextPdf(name))
                Files.setLastModifiedTime(rig.libRoot.resolve(name), FileTime.fromMillis(300 * DAY))
            }
            rig.session.rescan()
            val dao = rig.db.documentDao()
            // delta waits at its mtime; echo and bravo share a creation date, so the name decides.
            mapOf("alpha.pdf" to 10 * DAY, "charlie.pdf" to 20 * DAY, "bravo.pdf" to 30 * DAY, "echo.pdf" to 30 * DAY)
                .forEach { (name, created) -> dao.fillCreatedAt(rig.fs.sha256(name), created) }

            val repo = DocumentRepositoryImpl(rig.db)

            suspend fun byCreated(ascending: Boolean) =
                repo
                    .observeDocuments(LibraryFilter(), LibrarySort(SortField.Created, ascending))
                    .first()
                    .map { it.doc.fileName }

            val asc = byCreated(ascending = true)
            asc shouldContainExactly listOf("alpha.pdf", "charlie.pdf", "bravo.pdf", "echo.pdf", "delta.pdf")
            byCreated(ascending = false) shouldContainExactly asc.reversed()
        }

    @Test
    fun queryReturnsSnippet() =
        appSessionTest { rig ->
            rig.writePdf("inv.pdf", PdfFixtures.embeddedTextPdf("invoice acme corporation total"))
            rig.writePdf("other.pdf", PdfFixtures.embeddedTextPdf("unrelated grocery list"))
            rig.session.rescan()
            val inv = rig.fs.sha256("inv.pdf")

            // Run the real OCR pipeline (embedded text) to populate FTS content.
            rig.session.rescan() // ensures docs queued
            drainOcr(rig)

            val results =
                rig.session.documents
                    .observeDocuments(
                        LibraryFilter(query = "invoice"),
                        LibrarySort(),
                    ).first()
            ids(results) shouldContainExactly listOf(inv)
            results.first().snippet.shouldNotBeNull()
        }

    /**
     * The palette's search: the best live matches, at most as many as asked for, with the snippet a
     * full-text hit shows; a trashed match is left out.
     */
    @Test
    fun searchDocumentsReturnsAtMostTheLimitOfLiveMatches() =
        appSessionTest { rig ->
            listOf("alpha", "bravo", "charlie", "delta").forEach {
                rig.writePdf("$it.pdf", PdfFixtures.embeddedTextPdf("invoice $it"))
            }
            rig.session.rescan()
            drainOcr(rig)
            rig.session.docLifecycle.trashDoc(rig.fs.sha256("alpha.pdf"))

            val found = rig.session.documents.searchDocuments("invoice", limit = 2)

            found.size shouldBe 2
            found.none { it.doc.fileName == "alpha.pdf" } shouldBe true
            found.all { it.snippet != null } shouldBe true
            rig.session.documents
                .searchDocuments("invoice", limit = 10)
                .size shouldBe 3
            // A limit as large as there is means every match, as the command line's `--limit` may ask.
            rig.session.documents
                .searchDocuments("invoice", limit = Int.MAX_VALUE)
                .size shouldBe 3
            rig.session.documents
                .searchDocuments("zebra", limit = 10)
                .size shouldBe 0
        }

    /** A sorted search: the query's live matches alone, in the sort's order rather than best match first. */
    @Test
    fun sortedDocumentsListsTheMatchesInTheSortOrder() =
        appSessionTest { rig ->
            listOf("charlie", "alpha", "delta", "bravo").forEach {
                rig.writePdf("$it.pdf", PdfFixtures.embeddedTextPdf("invoice $it"))
            }
            rig.writePdf("letter.pdf", PdfFixtures.embeddedTextPdf("a letter"))
            rig.session.rescan()
            drainOcr(rig)
            rig.session.docLifecycle.trashDoc(rig.fs.sha256("delta.pdf"))

            val sorted =
                rig.session.documents.sortedDocuments(
                    LibraryFilter(query = "invoice"),
                    LibrarySort(SortField.Name, ascending = false),
                )

            sorted.map { it.doc.fileName } shouldContainExactly listOf("charlie.pdf", "bravo.pdf", "alpha.pdf")
            sorted.all { it.snippet == null } shouldBe true

            // Without a query, or with a blank one, every live document; a query nothing matches, none.
            suspend fun names(query: String?) =
                rig.session.documents
                    .sortedDocuments(LibraryFilter(query = query), LibrarySort(SortField.Name, ascending = true))
                    .map { it.doc.fileName }
            val everyLive = listOf("alpha.pdf", "bravo.pdf", "charlie.pdf", "letter.pdf")
            names(null) shouldContainExactly everyLive
            names("  ") shouldContainExactly everyLive
            names("zebra") shouldContainExactly emptyList()
        }

    /** An id list too long to bind in one statement narrows the result like a short one does. */
    @Test
    fun aLongIdListNarrowsAlongsideTheRestOfTheFilter() =
        appSessionTest { rig ->
            listOf("alpha", "bravo", "charlie").forEach {
                rig.writePdf("$it.pdf", PdfFixtures.embeddedTextPdf("invoice $it"))
            }
            rig.session.rescan()
            drainOcr(rig)
            val (a, b, c) = listOf("alpha.pdf", "bravo.pdf", "charlie.pdf").map { rig.fs.sha256(it) }
            rig.session.meta.addTag(listOf(a, b), "x")
            val repo = DocumentRepositoryImpl(rig.db)

            suspend fun matching(filter: LibraryFilter) = ids(repo.observeDocuments(filter, LibrarySort()).first())

            val selected = listOf(a, c)
            val long = selected + (1..BIND_CHUNK).map { it.toString(16).padStart(64, '0') }
            for (docIds in listOf(selected, long)) {
                matching(LibraryFilter(docIds = docIds)) shouldContainExactlyInAnyOrder listOf(a, c)
                matching(LibraryFilter(docIds = docIds, tagsAll = listOf("x"))) shouldContainExactly listOf(a)
                matching(LibraryFilter(docIds = docIds, query = "invoice")) shouldContainExactlyInAnyOrder
                    listOf(a, c)
            }
        }

    /**
     * An id filter of any length stays in the SQL as one bind on the primary key, so a selection
     * reads its own rows and no others, even past SQLite's bind-variable limit, under every sort.
     */
    @Test
    fun anIdFilterOfAnyLengthIsOneBindLookedUpByPrimaryKey() =
        runTest {
            val statements = StatementLog()
            IndexRig.create(statements).use { rig ->
                listOf("a", "b", "c", "d").forEach { rig.writePdf("$it.pdf", it) }
                rig.rescan()
                val dao = rig.db.documentDao()
                val (a, b, c) = listOf("a.pdf", "b.pdf", "c.pdf").map { checkNotNull(dao.rowAtPath(it)).docId }
                dao.upsert(checkNotNull(dao.getByDocId(b)).copy(trashed = true))
                val repo = DocumentRepositoryImpl(rig.db)
                val sorts = listOf(LibrarySort()) + listOf(SortField.Name, SortField.Size).map { LibrarySort(it, true) }

                for (unknown in listOf(BIND_CHUNK + 100, SQLITE_MAX_VARIABLE_NUMBER + 7_000)) {
                    val docIds = listOf(a, b, c) + (1..unknown).map { it.toString(16).padStart(64, '0') }
                    for (sort in sorts) {
                        statements.clear()
                        val found = repo.observeDocuments(LibraryFilter(docIds = docIds), sort).first()
                        val sql = statements.statements.single { it.startsWith("SELECT d.* FROM ") }

                        withClue("${docIds.size} ids, $sort: $sql") {
                            ids(found) shouldContainExactlyInAnyOrder listOf(a, c)
                            sql shouldContain "d.docId = ids.value"
                            sql.count { it == '?' } shouldBe 1
                            // The documents are read once per id, through the primary key, and no other way.
                            rig.db.queryPlan(sql).filter { readsDocuments.containsMatchIn(it) } shouldBe
                                listOf("SEARCH d USING INDEX sqlite_autoindex_documents_1 (docId=?)")
                        }
                    }
                }
            }
        }

    private suspend fun drainOcr(rig: AppSessionRig) {
        // Drive the pipeline synchronously through each pending queue entry.
        val pipeline = buildPipeline(rig)
        while (pipeline.processNext()) {
            // processNext does the work; the loop only runs it until the queue is empty.
        }
    }

    private fun buildPipeline(rig: AppSessionRig): OcrPipeline =
        OcrPipeline(
            fs = rig.fs,
            pdfEngine = PdfBoxEngine(),
            engines = OcrEngineSelector(local = FakeOcrEngine.unavailable()),
            index = rig.db,
            ocrQueueDao = rig.deviceDb.ocrQueueDao(),
            deviceId = rig.session.deviceId,
            language = { "eng" },
        )

    private companion object {
        /** The bundled SQLite's bind-variable limit on desktop and Android. */
        const val SQLITE_MAX_VARIABLE_NUMBER = 32_766

        const val DAY = 24L * 60L * 60L * 1000L

        /** A query plan line that reads the library query's `documents d`. */
        val readsDocuments = Regex("""^(SCAN|SEARCH) d\b""")
    }
}
