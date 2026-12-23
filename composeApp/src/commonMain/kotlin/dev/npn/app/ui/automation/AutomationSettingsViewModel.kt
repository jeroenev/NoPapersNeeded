package dev.npn.app.ui.automation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.npn.app.ui.common.WhileSubscribedTimeout
import dev.npn.core.app.AutoMatchRuleRepository
import dev.npn.core.app.ReviewConfigFacade
import dev.npn.core.model.ReviewMode
import dev.npn.core.rules.AutoMatchRule
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** What the Automation pane shows. */
internal data class AutomationSettingsState(
    /** This device's settings, for the assistant's switches. */
    val snapshot: SettingsSnapshot,
    /** The library's auto-match rules in run order; null until they load. */
    val rules: List<AutoMatchRule>? = null,
    val reviewMode: ReviewMode = ReviewMode.DEFAULT,
)

/** The Automation overview. It only reads: each step is changed where it lives. */
internal class AutomationSettingsViewModel(
    settings: SettingsRepository,
    rules: AutoMatchRuleRepository,
    reviewConfig: ReviewConfigFacade,
) : ViewModel() {
    val state: StateFlow<AutomationSettingsState> =
        combine(settings.settings, rules.observeRules(), reviewConfig.reviewMode, ::AutomationSettingsState)
            .stateIn(viewModelScope, WhileSubscribedTimeout, AutomationSettingsState(settings.settings.value))
}
