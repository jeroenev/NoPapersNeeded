package dev.npn.app

import dev.npn.app.ui.automation.AutomationSettingsViewModel
import dev.npn.core.rules.AutoMatchRule
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class AutomationSettingsTest : FakeSessionTest() {
    /** The Automation pane counts the library's rules as they change. */
    @Test
    fun thePaneStateCarriesTheLibrarysRules() =
        runTest(dispatcher) {
            val model = AutomationSettingsViewModel(settings, session.rules, session.reviewConfig)
            collecting(model.state)
            advanceUntilIdle()
            model.state.value.rules shouldBe emptyList()

            val rule = AutoMatchRule(id = "r", name = "Power", pattern = "electricity", enabled = false)
            session.rules.rules.value = listOf(rule)
            advanceUntilIdle()

            model.state.value.rules shouldBe listOf(rule)
        }
}
