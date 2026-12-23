package dev.npn.app.ui.settings

import dev.npn.app.platform.FolderPick
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.uiText
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import dev.npn.core.watch.liesInLibrary
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import no_papers_needed.composeapp.generated.resources.*

/** The Import pane: the watched folder, and the languages text recognition reads. */
internal class ImportSettingsViewModel(
    private val settings: SettingsRepository,
    sink: MessageSink = MessageSink(),
    /** Whether a folder lies in the library; see [liesInLibrary]. */
    private val inLibrary: suspend (folder: String, library: String) -> Boolean = ::liesInLibrary,
) : MessagesViewModel(newViewModelScope(), sink) {
    /** This device's settings. */
    val snapshot: StateFlow<SettingsSnapshot> = settings.settings

    /** Change a plain setting, as `edit { it.copy(field = value) }`. */
    fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) =
        launchReporting(Res.string.common_save_setting_failed) { settings.edit(transform) }

    /**
     * A folder was picked to watch: its location replaces the watched folder, while a folder whose
     * access Android would not keep, or one in the library, leaves the one before and says so.
     */
    fun watchedFolderPicked(pick: FolderPick) {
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
}
