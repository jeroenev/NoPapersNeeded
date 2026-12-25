package dev.npn.app.ui.settings

import androidx.lifecycle.viewModelScope
import dev.npn.app.platform.recentLogTail
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.diagnostics.ProblemReporter
import dev.npn.app.ui.diagnostics.buildProblemReport
import dev.npn.core.app.LibrarySession
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import no_papers_needed.composeapp.generated.resources.*

/** The About pane: whether the app looks for updates, and the "Report a problem" bundle. */
internal class AboutSettingsViewModel(
    private val settings: SettingsRepository,
    /** What a report counts: it asks most facets for a number, so it takes the session itself. */
    session: LibrarySession,
    /** The AI endpoint as typed: a report names its model, and scrubs its key and address by value. */
    drafts: AiEndpointDrafts,
    sink: MessageSink = MessageSink(),
    /** Where the diagnostics report's counts and log scrub run; a test passes its dispatcher. */
    compute: CoroutineDispatcher = Dispatchers.Default,
    /** The recent log tail; a test avoids touching the real log file. */
    readLog: suspend (Long) -> String = ::recentLogTail,
) : MessagesViewModel(newViewModelScope(), sink) {
    /** This device's settings, for the update check. */
    val snapshot: StateFlow<SettingsSnapshot> = settings.settings

    /** The bundle a "Report a problem" tap built, from building to handed-off. */
    val problemReporter =
        ProblemReporter(viewModelScope, compute, ::message) {
            // Not [AiEndpointDrafts.current]: that waits for a keyring the user may not have unlocked, and
            // a key this run has not read is in no line of its log.
            buildProblemReport(drafts.over(settings.settings.value), session, readLog, session.log)
        }

    fun setUpdateCheck(on: Boolean) =
        launchReporting(Res.string.common_save_setting_failed) { settings.edit { it.copy(updateCheckEnabled = on) } }
}
