package dev.npn.app.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.reasonText
import dev.npn.app.ui.common.uiState
import dev.npn.app.ui.common.uiText
import dev.npn.core.app.MaintenanceFacade
import dev.npn.core.settings.SettingsRepository
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import no_papers_needed.composeapp.generated.resources.*

/**
 * The settings screen itself: which pane is picked, the search in the list of them, and what several
 * panes share ([SettingsPaneHost]). Each pane's own state and writes are in its own viewmodel, which
 * takes only the facets that pane needs.
 */
class SettingsViewModel(
    settings: SettingsRepository,
    private val maintenance: MaintenanceFacade,
    /** What the screen's back-stack entry saves for a restored process; a new one opens it afresh. */
    saved: SavedStateHandle = SavedStateHandle(),
    /** The screen's messages, which its panes' viewmodels send theirs through too. */
    internal val sink: MessageSink = MessageSink(),
) : MessagesViewModel(newViewModelScope(), sink) {
    /** What is typed into the AI endpoint's fields, which the About pane's problem report reads too. */
    internal val aiDrafts = AiEndpointDrafts(settings, viewModelScope, sink)

    /**
     * The pane picked on a wide window, where picking one is a selection rather than navigation
     * ([SettingsScreen]). Kept here rather than in the screen: the change of the app's language
     * that the Appearance pane makes rebuilds the screen, and must leave that pane open.
     */
    private val pickedState = saved.uiState<SettingsCategoryId?>(PICKED_KEY, null)
    val picked: StateFlow<SettingsCategoryId?> = pickedState.flow

    fun pick(id: SettingsCategoryId?) = pickedState.set(id)

    /**
     * What is typed into the table of contents' search. Kept here, as [picked] is: the list leaves
     * the screen when a compact window shows a pane, and a change of language rebuilds it.
     */
    private val categoryQueryState = saved.uiState(CATEGORY_QUERY_KEY, "")
    val categoryQuery: StateFlow<String> = categoryQueryState.flow

    fun searchCategories(query: String) = categoryQueryState.set(query)

    init {
        viewModelScope.launch { reportVerificationFailures() }
    }

    /** Say once why a check failed, whichever screen started it, and clear it so no other says it again. */
    private suspend fun reportVerificationFailures() {
        maintenance.verification.collect { run ->
            val failure = run.failure ?: return@collect
            maintenance.clearVerification()
            message(uiText(Res.string.common_settings_verify_failed, failure.reasonText()))
        }
    }

    /** A library folder was picked that has no path on the device (a cloud provider's). */
    fun folderNotOnDevice() = message(uiText(Res.string.common_folder_not_on_device))

    private companion object {
        const val PICKED_KEY = "settings.picked"
        const val CATEGORY_QUERY_KEY = "settings.categoryQuery"
    }
}
