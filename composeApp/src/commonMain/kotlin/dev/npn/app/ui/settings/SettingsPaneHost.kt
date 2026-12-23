package dev.npn.app.ui.settings

import dev.npn.core.app.LibrarySession
import dev.npn.core.security.AppLock
import dev.npn.core.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope

/**
 * What the settings screen hands every pane: what a pane builds its viewmodel from, and the ways out
 * of it ([navigation]).
 *
 * A pane's viewmodel lives in the screen's store, so it is built when its pane is first shown and
 * then kept until Settings is left: a draft, a sign-in or a self-test under way goes on while another
 * pane is open, or the window changes its layout. It takes only the facets its pane needs from here.
 * What more than one pane needs is the screen's own ([screen]): above all the messages, which all go
 * through the screen's one [SettingsViewModel.sink], so one is shown whichever pane is open by then.
 */
internal class SettingsPaneHost(
    val screen: SettingsViewModel,
    val settings: SettingsRepository,
    val session: LibrarySession,
    val appLock: AppLock,
    /** The app's scope, which outlives the screen. */
    val outliving: CoroutineScope,
    val navigation: SettingsNavigation,
)

/** Where a settings pane leads. */
internal interface SettingsNavigation {
    /** Pick another library folder; a document with unsaved changes is offered back first. */
    fun changeLibrary()

    fun openAutoMatchRules()

    /** Open the spend page of one kind of AI work, by its [AiSpendKinds] key. */
    fun openAiSpendKind(kind: String)

    /** Open the devices that share the library ([DevicesScreen]). */
    fun openDevices()

    /** Open another category's pane, as picking it in the list does. */
    fun openCategory(id: SettingsCategoryId)

    /** Open [docId]'s detail, for a conflict or check finding that still names a document. */
    fun openDocument(docId: String)
}
