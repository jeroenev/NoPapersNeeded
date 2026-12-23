package dev.npn.app

import androidx.lifecycle.SavedStateHandle
import dev.npn.app.platform.FolderPick
import dev.npn.app.platform.copyToClipboard
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.settings.AboutSettingsViewModel
import dev.npn.app.ui.settings.AiSettingsViewModel
import dev.npn.app.ui.settings.CloudOAuthApps
import dev.npn.app.ui.settings.CloudSetupActions
import dev.npn.app.ui.settings.CloudSyncSettingsViewModel
import dev.npn.app.ui.settings.DocumentSettingsViewModel
import dev.npn.app.ui.settings.EmailSettingsViewModel
import dev.npn.app.ui.settings.LibrarySettingsViewModel
import dev.npn.app.ui.settings.SecuritySettingsViewModel
import dev.npn.app.ui.settings.SettingsCategoryId
import dev.npn.app.ui.settings.SettingsNavigation
import dev.npn.app.ui.settings.SettingsPaneActions
import dev.npn.app.ui.settings.SettingsPaneHost
import dev.npn.app.ui.settings.SettingsViewModel
import dev.npn.core.ai.AiConfig
import dev.npn.core.ai.AiSelfTestReport
import dev.npn.core.security.AppLock
import dev.npn.core.security.LockCrypto
import dev.npn.core.settings.SettingsSnapshot
import dev.npn.core.sync.RcloneProvider
import dev.npn.core.util.MonotonicClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** A Settings viewmodel that counts the library folder and any folder under it as in the library. */
internal fun SessionFakes.settingsVm(
    settings: FakeSettingsRepository = this.settings,
    session: FakeLibrarySession = this.session,
    saved: SavedStateHandle = SavedStateHandle(),
) = SettingsViewModel(
    settings,
    session,
    inLibrary = { folder, library -> folder == library || folder.startsWith("$library/") },
    saved = saved,
)

internal fun SessionFakes.emailSettingsVm() = EmailSettingsViewModel(session.mail)

internal fun librarySettingsVm(
    session: FakeLibrarySession,
    settings: FakeSettingsRepository = FakeSettingsRepository(),
    sink: MessageSink = MessageSink(),
    copy: suspend (String) -> Unit = ::copyToClipboard,
) = LibrarySettingsViewModel(
    settings,
    session.storagePath,
    session.fieldRegistry,
    session.maintenance,
    session.content,
    session.sync,
    sink,
    copy,
)

internal fun cloudSyncSettingsVm(
    session: FakeLibrarySession,
    oauthApps: CloudOAuthApps = CloudOAuthApps.NONE,
    outliving: CoroutineScope? = null,
) = CloudSyncSettingsViewModel(
    session.sync,
    session.documents,
    FakeSettingsRepository(),
    outliving,
    newRemoteName = { type -> "$type-1" },
    oauthApps = oauthApps,
)

internal fun documentSettingsVm(
    session: FakeLibrarySession,
    saved: SavedStateHandle = SavedStateHandle(),
) = DocumentSettingsViewModel(
    session.fieldRegistry,
    session.reviewConfig,
    session.reminders,
    session.trashRetention,
    saved,
)

/** An AI pane viewmodel over [screen]'s drafts and messages. */
internal fun aiSettingsVm(
    settings: FakeSettingsRepository,
    screen: SettingsViewModel,
    session: FakeLibrarySession = FakeLibrarySession(),
    selfTest: suspend (AiConfig) -> AiSelfTestReport = { error("no self-test expected") },
) = AiSettingsViewModel(settings, session.aiSpend, screen.aiDrafts, screen.sink, selfTest)

/** An About pane viewmodel over [screen]'s drafts and messages. */
internal fun aboutSettingsVm(
    settings: FakeSettingsRepository,
    session: FakeLibrarySession,
    screen: SettingsViewModel,
    compute: CoroutineDispatcher,
    readLog: suspend (Long) -> String = { "" },
) = AboutSettingsViewModel(settings, session, screen.aiDrafts, screen.sink, compute, readLog)

/** A Security pane viewmodel that makes a new secret's hash at the cheapest cost allowed. */
internal fun securitySettingsVm(
    settings: FakeSettingsRepository,
    lockDispatcher: CoroutineDispatcher,
    lock: AppLock = AppLock(settings.settings.value.appLock, MonotonicClock { 0L }),
) = SecuritySettingsViewModel(
    settings,
    lock,
    createLockCredential = { LockCrypto.create(it, iterations = LockCrypto.MIN_ITERATIONS) },
    lockDispatcher = lockDispatcher,
)

/** Settings pane actions that do nothing; a test overrides the ones it watches. */
internal open class NoSettingsPaneActions : SettingsPaneActions {
    override fun edit(transform: (SettingsSnapshot) -> SettingsSnapshot) = Unit

    override fun watchedFolderPicked(pick: FolderPick) = Unit

    override fun changeLibrary() = Unit

    override fun openAutoMatchRules() = Unit

    override fun openAiSpendKind(kind: String) = Unit

    override fun openDevices() = Unit

    override fun openCategory(id: SettingsCategoryId) = Unit

    override fun openDocument(docId: String) = Unit
}

/** A setup wizard that does nothing, for a pane rendered without a view model. */
internal object NoCloudSetupActions : CloudSetupActions {
    override fun start() = Unit

    override fun chooseProvider(provider: RcloneProvider) = Unit

    override fun setValue(
        option: String,
        value: String,
    ) = Unit

    override fun submit() = Unit

    override fun cancel() = Unit

    override fun openFolder(name: String) = Unit

    override fun openFolderUp() = Unit

    override fun createFolder(name: String) = Unit

    override fun useFolder() = Unit

    override fun changeFolder() = Unit

    override fun disconnect() = Unit
}

/** Ways out of a settings pane that lead nowhere. */
internal object NoSettingsNavigation : SettingsNavigation {
    override fun changeLibrary() = Unit

    override fun openAutoMatchRules() = Unit

    override fun openAiSpendKind(kind: String) = Unit

    override fun openDevices() = Unit

    override fun openCategory(id: SettingsCategoryId) = Unit

    override fun openDocument(docId: String) = Unit
}

/** What the settings screen hands its panes, over these fakes; a pane rendered with it builds its own viewmodel. */
internal fun SessionFakes.settingsPaneHost() =
    SettingsPaneHost(
        screen = settingsVm(),
        settings = settings,
        session = session,
        appLock = AppLock(settings.settings.value.appLock, MonotonicClock { 0L }),
        outliving = CoroutineScope(Dispatchers.Unconfined),
        navigation = NoSettingsNavigation,
    )
