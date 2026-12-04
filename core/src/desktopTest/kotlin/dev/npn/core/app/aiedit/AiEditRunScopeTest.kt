package dev.npn.core.app.aiedit

import dev.npn.core.app.LibraryFilter
import dev.npn.core.app.LibrarySort
import dev.npn.core.app.SavedView
import dev.npn.core.app.SortField
import dev.npn.core.app.reviewQueueFilter
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.ReviewMode
import dev.npn.core.testing.doc
import dev.npn.core.testing.listItem
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * Which documents a run's scope asks the library for. The tests check the query a scope makes, not
 * the documents it returns, so they ignore what `docsFor` gives back.
 */
@Suppress("IgnoredReturnValue")
class AiEditRunScopeTest {
    @Test
    fun selectionScopeQueriesTheSelectedIds() =
        runTest {
            val h = AiEditRunHarness(selection = listOf("a", "c"))
            h.documents.documents.value = listOf(listItem("a"), listItem("b"), listItem("c"))

            val docs = h.run.docsFor(key(scope = EditScope.SELECTION)).first()

            docs.map { it.doc.docId } shouldContainExactly listOf("a", "c")
            h.documents.observedFilters
                .single()
                .first shouldBe LibraryFilter(docIds = listOf("a", "c"))
        }

    /**
     * A scope with nothing to select asks the library nothing: an empty id list is no constraint at
     * all to the library query, and no autofill field enabled must not degrade into "all documents".
     */
    @Test
    fun aScopeWithNothingToSelectSelectsNothing() =
        runTest {
            suspend fun selectsNothing(
                name: String,
                key: ScopeKey,
            ) = withClue(name) {
                val h = AiEditRunHarness()
                h.documents.documents.value = listOf(listItem("a"))

                h.run.docsFor(key).first() shouldBe emptyList()
                h.documents.observedFilters shouldBe emptyList()
            }

            selectsNothing("a selection scope without a selection", key(scope = EditScope.SELECTION))
            selectsNothing("a saved-view scope without a view", key(scope = EditScope.SAVED_VIEW, savedView = null))
            selectsNothing(
                "a missing-fields scope with no fields",
                key(scope = EditScope.MISSING_FIELDS, missing = emptyList()),
            )
        }

    @Test
    fun savedViewScopeUsesTheViewFilterAndSort() =
        runTest {
            val h = AiEditRunHarness()
            val view =
                SavedView(
                    id = "v1",
                    name = "Invoices",
                    filter = LibraryFilter(tagsAll = listOf("invoice")),
                    sort = LibrarySort(SortField.Name, ascending = true),
                )

            h.run.docsFor(key(scope = EditScope.SAVED_VIEW, savedView = view))

            h.documents.observedFilters.single() shouldBe (view.filter to view.sort)
        }

    @Test
    fun missingFieldsScopeFiltersOnTheChosenFields() =
        runTest {
            val h = AiEditRunHarness()
            val missing = listOf(FieldKeys.CORRESPONDENT, FieldKeys.DOC_DATE)

            h.run.docsFor(key(scope = EditScope.MISSING_FIELDS, missing = missing))

            h.documents.observedFilters
                .single()
                .first.missingFields shouldContainExactly missing
        }

    @Test
    fun untaggedReviewQueueAndAllMapToTheirFilters() =
        runTest {
            val h = AiEditRunHarness()

            h.run.docsFor(key(scope = EditScope.UNTAGGED))
            h.run.docsFor(key(scope = EditScope.REVIEW_QUEUE))
            h.run.docsFor(key(scope = EditScope.ALL))

            h.documents.observedFilters.map { it.first } shouldContainExactly
                listOf(
                    LibraryFilter(untaggedOnly = true),
                    LibraryFilter(unreviewedOrUntagged = true),
                    LibraryFilter(),
                )
        }

    /** The review queue lists what the library's review preset lists, in either review mode. */
    @Test
    fun reviewQueueScopeFollowsTheReviewMode() =
        runTest {
            val h = AiEditRunHarness()

            for (mode in ReviewMode.entries) h.run.docsFor(key(scope = EditScope.REVIEW_QUEUE, reviewMode = mode))

            h.documents.observedFilters.map { it.first } shouldContainExactly
                ReviewMode.entries.map { it.reviewQueueFilter() }
        }
}
