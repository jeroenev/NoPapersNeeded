package dev.npn.app

import dev.npn.app.ui.settings.SettingsCategoryId
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import no_papers_needed.composeapp.generated.resources.*
import kotlin.test.Test

class SettingsViewModelTest : FakeSessionTest() {
    private fun vm() = settingsVm()

    /**
     * A restored process shows Settings as the user left it: the pane picked on a wide window and
     * the search typed into the list.
     */
    @Test
    fun aRestoredProcessKeepsThePaneAndTheSearch() =
        runTest(dispatcher) {
            val screen = recreatable { settingsVm(settings, session, it) }
            screen.vm.apply {
                pick(SettingsCategoryId.DOCUMENTS)
                searchCategories("field")
            }

            val restored = screen.recreate(this, { model -> combine(model.picked, model.categoryQuery, ::Pair) })
            restored.picked.value shouldBe SettingsCategoryId.DOCUMENTS
            restored.categoryQuery.value shouldBe "field"
        }

    /** Every pane's messages go through the screen's one queue, so one is shown whichever pane is open. */
    @Test
    fun aPanesMessageReachesTheScreen() =
        runTest(dispatcher) {
            settings.failEdit = { error("disk full") }
            val screen = vm()
            val messages = collecting(screen.messages.map { it.text })

            aiSettingsVm(settings, screen).edit { it.copy(aiEnabled = true) }
            advanceUntilIdle()

            messages shouldContainExactly listOf(failure(Res.string.common_save_setting_failed, "disk full"))
        }
}
