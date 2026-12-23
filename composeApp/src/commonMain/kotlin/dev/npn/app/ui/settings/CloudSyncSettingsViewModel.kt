package dev.npn.app.ui.settings

import androidx.lifecycle.viewModelScope
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.WhileSubscribedTimeout
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.core.app.DocumentRepository
import dev.npn.core.app.LibraryFilter
import dev.npn.core.model.LibrarySort
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import dev.npn.core.sync.CloudSyncConfig
import dev.npn.core.sync.EngineProblem
import dev.npn.core.sync.SyncFacade
import dev.npn.core.sync.SyncFailure
import dev.npn.core.sync.SyncHealth
import dev.npn.core.sync.SyncOutcome
import dev.npn.core.sync.SyncStatus
import dev.npn.core.sync.TransportAvailability
import dev.npn.core.util.reason
import dev.npn.core.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import no_papers_needed.composeapp.generated.resources.*

/**
 * What the cloud sync pane shows: this library's remote and schedule on this device ([config]), the
 * live pass ([status]), whether the transfer engine answers ([transport], null until the pane
 * asked), how the last manual "sync now" ended ([outcome], cleared when any new pass starts), and
 * the setup wizard's step ([setup], null while it is closed) on a device that wired one
 * ([setupAvailable]). [health] is the status read as the screen says it, and [conflictDocuments]
 * names the documents its conflicts still point at, when they exist.
 */
internal data class CloudSyncState(
    val config: CloudSyncConfig = CloudSyncConfig.DISABLED,
    val status: SyncStatus = SyncStatus(),
    val transport: TransportAvailability? = null,
    val outcome: SyncOutcome? = null,
    val setup: CloudSetupState? = null,
    val setupAvailable: Boolean = false,
    val health: SyncHealth = SyncHealth(),
    val conflictDocuments: Map<String, ConflictDocument> = emptyMap(),
)

/** A document a conflict can be linked to, by the title the user knows it by. */
internal data class ConflictDocument(
    val title: String,
)

/**
 * The Cloud sync pane: the library's remote and schedule on this device, asking for a pass, and the
 * wizard that connects a remote ([cloud]).
 */
internal class CloudSyncSettingsViewModel(
    private val sync: SyncFacade,
    /** The library's documents, for the titles of those a conflict names. */
    documents: DocumentRepository,
    settings: SettingsRepository,
    /**
     * A scope that outlives this viewmodel (the app's), where [onCleared] forgets a remote the cloud
     * wizard signed in to and never finished with; none, and that is left to the next wizard run.
     */
    private val outliving: CoroutineScope? = null,
    sink: MessageSink = MessageSink(),
    /**
     * The name the cloud setup wizard gives a remote it creates for a provider type: unique per setup,
     * so connecting a second account (or a second library) never overwrites the first one's sign-in.
     */
    newRemoteName: (type: String) -> String = ::newCloudRemoteName,
    /** The OAuth apps a remote the cloud setup wizard creates signs in through. */
    oauthApps: CloudOAuthApps = CloudOAuthApps.BUILT_IN,
) : MessagesViewModel(newViewModelScope(), sink) {
    /** This device's settings, for where the library is. */
    val snapshot: StateFlow<SettingsSnapshot> = settings.settings

    /**
     * How the last manual sync ended; null while none was asked for, one is under way, or a later
     * (automatic) pass has started since — its result is what the status then shows.
     */
    private val syncOutcome = MutableStateFlow<SyncOutcome?>(null)

    init {
        // Not a step of the pane's state: a pass that starts while no pane shows this clears it too.
        viewModelScope.launch { sync.status.collect { if (it.running) syncOutcome.value = null } }
    }

    /** Whether the transfer engine answers, probed on demand via [probeTransport]. */
    private val transport = MutableStateFlow<TransportAvailability?>(null)

    private var probeJob: Job? = null

    /** The in-app setup wizard (provider, sign-in, folder) behind the pane's controls. */
    val cloud =
        CloudSetupController(
            scope = viewModelScope,
            setup = { sync.setup },
            readRemote = { sync.config.first().remote },
            persistRemote = { remote -> configureCloud { it.copy(remote = remote) } },
            disconnectRemote = ::disconnectCloud,
            newRemoteName = newRemoteName,
            oauthApps = oauthApps,
        )

    /**
     * The documents the last pass's conflicts name, when the library still shows them: a conflict is
     * easier to act on with a title than with the remote path it kept.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val conflictDocuments: Flow<Map<String, ConflictDocument>> =
        sync.health
            .map { health -> health.conflicts.mapNotNull { it.docId }.distinct() }
            .distinctUntilChanged()
            .flatMapLatest { ids ->
                if (ids.isEmpty()) {
                    flowOf(emptyMap())
                } else {
                    documents.observeDocuments(LibraryFilter(docIds = ids), LibrarySort()).map { items ->
                        items.associate { item ->
                            item.doc.docId to ConflictDocument(item.doc.displayTitle)
                        }
                    }
                }
            }

    val state: StateFlow<CloudSyncState> =
        combine(
            combine(sync.config, sync.status, ::Pair),
            combine(transport, syncOutcome, ::Pair),
            combine(sync.health, conflictDocuments, ::Pair),
            cloud.state,
        ) { (config, status), (engine, outcome), (health, docs), setup ->
            CloudSyncState(config, status, engine, outcome, setup, cloud.available, health, docs)
        }.stateIn(viewModelScope, WhileSubscribedTimeout, CloudSyncState())

    private fun configureCloud(change: (CloudSyncConfig) -> CloudSyncConfig) =
        launchReporting(Res.string.common_save_setting_failed) { sync.configure(change) }

    /** Turn this library's automatic passes on or off. */
    fun setCloudAutomatic(on: Boolean) = configureCloud { it.copy(enabled = on) }

    /** How often automatic passes run for this library, in minutes. */
    fun setCloudInterval(minutes: Int) = configureCloud { it.copy(intervalMinutes = minutes) }

    /**
     * Stop syncing this library and forget the remote's sign-in on this device: the remote the wizard
     * created for it goes from the engine's configuration, tokens and all. A connection string has
     * no stored remote to forget.
     */
    private fun disconnectCloud(remote: String) =
        launchReporting(Res.string.common_settings_cloud_disconnect_failed) {
            sync.configure { it.copy(remote = null, enabled = false) }
            val colon = remote.indexOf(':')
            if (colon > 0) sync.setup?.deleteRemote(remote.substring(0, colon))
        }

    /** Ask the transfer engine whether it is usable; the pane asks when it opens. Only the latest probe answers. */
    fun probeTransport() {
        probeJob?.cancel()
        probeJob =
            viewModelScope.launch {
                transport.value =
                    runCatchingCancellable { sync.transportAvailability() }.getOrElse { failure ->
                        TransportAvailability.Failed(EngineProblem.ERROR, failure.reason())
                    }
            }
    }

    /** Run a cloud sync pass now and keep its outcome for the pane; progress streams through the status. */
    fun syncNow() {
        viewModelScope.launch {
            syncOutcome.value = null
            // The facade is not supposed to throw, but a UI scope must not be the thing that finds out.
            syncOutcome.value =
                runCatchingCancellable { sync.syncNow() }.getOrElse { failure ->
                    SyncOutcome.Failed(SyncFailure.UNKNOWN, failure.reason())
                }
        }
    }

    override fun onCleared() {
        // Leaving the screen mid-run (a question after sign-in, or the folder step) would leave the
        // remote it signed in to, token and all, in the engine's configuration, where nothing would
        // ever remove it: forget it where the leaving cannot cut that short.
        val setup = sync.setup
        if (setup != null) outliving?.launch { cloud.forgetUnfinished(setup) }
        super.onCleared()
    }
}
