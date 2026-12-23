package dev.npn.app

import androidx.lifecycle.ViewModelStore
import dev.npn.app.ui.settings.FieldDialog
import dev.npn.app.ui.settings.ReviewMigration
import dev.npn.core.model.FieldDef
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.FieldType
import dev.npn.core.model.ReviewMode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test

/** The Documents settings pane: the field manager, the review workflow and the trash's retention. */
class DocumentSettingsTest : FakeSessionTest() {
    /**
     * A restored process shows the field being edited. What is typed into the field's dialog is the
     * composable's own saveable state.
     */
    @Test
    fun aRestoredProcessKeepsTheOpenDialog() =
        runTest(dispatcher) {
            val screen = recreatable { documentSettingsVm(session, it) }
            screen.vm.openFieldDialog(FieldDialog.Edit("invoiceNo"))

            val restored = screen.recreate(this, { combine(it.state, it.fieldDialog, ::Pair) })
            restored.fieldDialog.value shouldBe FieldDialog.Edit("invoiceNo")
        }

    @Test
    fun thePaneShowsTheLibrarysRetention() =
        runTest(dispatcher) {
            session.trashRetention.days.value = 14
            val model = documentSettingsVm(session)
            collecting(model.state)
            advanceUntilIdle()

            model.state.value.trashRetentionDays shouldBe 14
        }

    /**
     * The retention is the library's, and each saved value a journal event the purge acts on at
     * once: the field commits every number typed, the screen follows each at once, and only the last
     * is saved, when the field loses focus, never on a pause (the 1 of 14 must not be saved).
     */
    @Test
    fun aTrashRetentionIsSavedToTheLibraryWhenTheFieldLosesFocus() =
        runTest(dispatcher) {
            val model = documentSettingsVm(session)
            collecting(model.state)
            for (typed in listOf(1, 14)) {
                model.setTrashRetentionDays(typed)
                advanceUntilIdle()
                model.state.value.trashRetentionDays shouldBe typed
            }
            session.trashRetention.writes shouldBe emptyList()

            model.doneTypingTrashRetention()
            advanceUntilIdle()

            session.trashRetention.writes shouldContainExactly listOf(14)
            model.state.value.trashRetentionDays shouldBe 14
        }

    /**
     * Clearing the field leaves its last number (the 3 of 30) behind in the viewmodel: it must not
     * be saved when the field loses focus or the screen is left, as the field shows no number.
     */
    @Test
    fun aTrashRetentionClearedFromTheFieldIsNotSaved() =
        runTest(dispatcher) {
            val model = documentSettingsVm(session)
            val store = ViewModelStore().apply { put("settings", model) }

            model.setTrashRetentionDays(3)
            model.setTrashRetentionDays(null)
            model.doneTypingTrashRetention()
            store.clear()
            advanceUntilIdle()

            session.trashRetention.writes shouldBe emptyList()
        }

    /** A number typed after the field was cleared is saved as usual. */
    @Test
    fun aTrashRetentionTypedAfterClearingIsSaved() =
        runTest(dispatcher) {
            val model = documentSettingsVm(session)

            model.setTrashRetentionDays(3)
            model.setTrashRetentionDays(null)
            model.setTrashRetentionDays(60)
            model.doneTypingTrashRetention()
            advanceUntilIdle()

            session.trashRetention.writes shouldContainExactly listOf(60)
        }

    /** A retention typed just before the screen is left is saved all the same. */
    @Test
    fun aTrashRetentionTypedBeforeLeavingIsSaved() =
        runTest(dispatcher) {
            val model = documentSettingsVm(session)
            val store = ViewModelStore().apply { put("settings", model) }

            model.setTrashRetentionDays(7)
            runCurrent()
            store.clear()
            advanceUntilIdle()

            session.trashRetention.writes shouldContainExactly listOf(7)
        }

    /** A retention whose save failed stays on screen as typed, and the failure is said. */
    @Test
    fun aTrashRetentionWhoseSaveFailsStaysAsTyped() =
        runTest(dispatcher) {
            session.trashRetention.fail = { error("writes blocked") }
            val model = documentSettingsVm(session)
            collecting(model.state)
            val messages = collecting(model.messages.map { it.text })

            model.setTrashRetentionDays(7)
            model.doneTypingTrashRetention()
            advanceUntilIdle()

            model.state.value.trashRetentionDays shouldBe 7
            messages shouldContainExactly listOf(failure(Res.string.common_save_setting_failed, "writes blocked"))
        }

    @Test
    fun untaggedOnlyModeSetsModeWithoutMigration() =
        runTest(dispatcher) {
            val model = documentSettingsVm(session)
            model.setUntaggedOnlyMode()
            advanceUntilIdle()
            session.reviewConfig.reviewModeSets shouldContainExactly listOf(ReviewMode.UNTAGGED_ONLY)
            session.reviewConfig.migrations shouldBe emptyList()
        }

    @Test
    fun aFailedReviewModeSwitchIsReportedNotCrashed() =
        runTest(dispatcher) {
            session.reviewConfig.failSetReviewMode = { error("writes blocked") }
            val model = documentSettingsVm(session)
            val messages = collecting(model.messages.map { it.text })

            model.setUntaggedOnlyMode()
            model.setInboxWorkflowMode(ReviewMigration.MARK_NONE)
            advanceUntilIdle()

            messages shouldContainExactly
                List(2) { failure(Res.string.common_settings_review_workflow_failed, "writes blocked") }
        }

    /**
     * The inbox workflow runs the migration asked for before the mode flips: its flag is onlyTagged,
     * and marking none runs none.
     */
    @Test
    fun inboxWorkflowRunsItsMigrationThenSetsMode() =
        runTest(dispatcher) {
            val cases =
                listOf(
                    ReviewMigration.MARK_ALL to listOf(false),
                    ReviewMigration.MARK_TAGGED to listOf(true),
                    ReviewMigration.MARK_NONE to emptyList(),
                )
            for ((migration, migrations) in cases) {
                val library = FakeLibrarySession()
                documentSettingsVm(library).setInboxWorkflowMode(migration)
                advanceUntilIdle()
                withClue(migration) {
                    library.reviewConfig.migrations shouldContainExactly migrations
                    library.reviewConfig.reviewModeSets shouldContainExactly listOf(ReviewMode.INBOX_WORKFLOW)
                }
            }
        }

    /** The E-invoice fields switch shows the library's setting and writes it through the registry. */
    @Test
    fun theEInvoiceFieldsSwitchFollowsAndWritesTheLibrarysSetting() =
        runTest(dispatcher) {
            val model = documentSettingsVm(session)
            collecting(model.state)
            advanceUntilIdle()
            model.state.value.eInvoiceFields shouldBe false

            model.setEInvoiceFields(true)
            advanceUntilIdle()

            session.fieldRegistry.eInvoice.value shouldBe true
            model.state.value.eInvoiceFields shouldBe true
        }

    @Test
    fun fieldManagerActionsReachTheRegistry() =
        runTest(dispatcher) {
            val model = documentSettingsVm(session)
            val seeded = FieldKeys.seedDefinitions().map { it.key }

            // Moving swaps with the neighbour; a move past either end changes nothing.
            model.moveField(seeded[1], -1)
            model.moveField(seeded[1], -1)
            advanceUntilIdle()
            session.fieldRegistry.moves shouldContainExactly listOf(seeded[1] to -1, seeded[1] to -1)
            session.fieldRegistry.defs.value
                .map { it.key } shouldContainExactly
                listOf(seeded[1], seeded[0]) + seeded.drop(2)

            val def =
                FieldDef("amount", "Amount", FieldType.DECIMAL, showByDefault = true, aiEnabled = true, position = 9)
            model.saveField(def)
            model.removeField("amount", clearValues = true)
            advanceUntilIdle()
            session.fieldRegistry.upserts shouldContainExactly listOf(def)
            session.fieldRegistry.removals shouldContainExactly listOf("amount" to true)
        }
}
