package dev.npn.app.ui.settings

import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import kotlinx.coroutines.flow.StateFlow
import no_papers_needed.composeapp.generated.resources.*

/** The Appearance pane: how this device shows the library, and the app's language. */
internal class AppearanceSettingsViewModel(
    private val settings: SettingsRepository,
    sink: MessageSink = MessageSink(),
) : MessagesViewModel(newViewModelScope(), sink) {
    /** This device's settings. */
    val snapshot: StateFlow<SettingsSnapshot> = settings.settings

    /** Change a plain setting, as `edit { it.copy(field = value) }`. */
    fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) =
        launchReporting(Res.string.common_save_setting_failed) { settings.edit(transform) }
}
