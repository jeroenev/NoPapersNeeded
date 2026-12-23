package dev.npn.app.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.npn.app.platform.FolderPick
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.WhileSubscribedTimeout
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.reasonText
import dev.npn.app.ui.common.uiState
import dev.npn.app.ui.common.uiText
import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import dev.npn.core.watch.liesInLibrary
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import no_papers_needed.composeapp.generated.resources.*

/**
 * Settings screen view model. Device settings go through the one [SettingsRepository.edit]
 * mutation, so a pane edits a field with `edit { it.copy(field = value) }` and there is no
 * per-setting forwarder to keep in sync. The library's own settings (review mode, storage path,
 * trash retention) are written through the session; they, and the device settings that need
 * surrounding logic (provider switch clears the stale model list), keep their own methods.
 *
 * Extends [MessagesViewModel] so a failed write (properties-file I/O, storage errors) surfaces as a
 * "Could not update …" snackbar instead of being silently swallowed — every write is routed
 * through [launchReporting].
 */
class SettingsViewModel(
    private val settings: SettingsRepository,
    session: LibrarySession,
    /** Whether a folder lies in the library; see [liesInLibrary]. */
    private val inLibrary: suspend (folder: String, library: String) -> Boolean = ::liesInLibrary,
    /** What the screen's back-stack entry saves for a restored process; a new one opens it afresh. */
    saved: SavedStateHandle = SavedStateHandle(),
    /** The screen's messages, which its panes' viewmodels send theirs through too. */
    internal val sink: MessageSink = MessageSink(),
) : MessagesViewModel(newViewModelScope(), sink),
    SettingsActions {
    /** What is typed into the AI endpoint's fields, which the About pane's problem report reads too. */
    internal val aiDrafts = AiEndpointDrafts(settings, viewModelScope, sink)

    private val maintenance = session.maintenance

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

    /** What the panes without a viewmodel of their own show. */
    internal val paneState: StateFlow<SettingsPaneState> =
        settings.settings
            .map(::SettingsPaneState)
            .stateIn(viewModelScope, WhileSubscribedTimeout, SettingsPaneState(settings.settings.value))

    override fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) =
        launchReporting(Res.string.common_save_setting_failed) { settings.edit(transform) }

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

    override fun watchedFolderPicked(pick: FolderPick) {
        when (pick) {
            is FolderPick.Location -> watch(pick.value)

            FolderPick.AccessNotKept -> message(uiText(Res.string.common_folder_access_not_kept_watched))

            // No access could watch it, so the pick changes nothing.
            FolderPick.Unusable -> Unit
        }
    }

    /** Watch the folder at [location], unless it lies in the library: its files are the library's already. */
    private fun watch(location: String) =
        launchReporting(Res.string.common_save_setting_failed) {
            val library = settings.settings.first().libraryLocation
            if (library != null && inLibrary(location, library)) {
                message(uiText(Res.string.common_folder_in_library_watched))
            } else {
                settings.edit { it.copy(watchedFolder = location) }
            }
        }

    private companion object {
        const val PICKED_KEY = "settings.picked"
        const val CATEGORY_QUERY_KEY = "settings.categoryQuery"
    }
}
