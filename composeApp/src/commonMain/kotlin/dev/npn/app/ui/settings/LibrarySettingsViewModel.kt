package dev.npn.app.ui.settings

import androidx.lifecycle.viewModelScope
import dev.npn.app.platform.copyToClipboard
import dev.npn.app.ui.common.MessageSink
import dev.npn.app.ui.common.MessagesViewModel
import dev.npn.app.ui.common.WhileSubscribedTimeout
import dev.npn.app.ui.common.newViewModelScope
import dev.npn.app.ui.common.uiText
import dev.npn.core.app.DocContentFacade
import dev.npn.core.app.FieldRegistry
import dev.npn.core.app.LibraryVerificationProgress
import dev.npn.core.app.LibraryVerificationReport
import dev.npn.core.app.MaintenanceFacade
import dev.npn.core.app.StoragePathFacade
import dev.npn.core.model.FieldType
import dev.npn.core.pathrules.StoragePathContext
import dev.npn.core.pathrules.StoragePathExpansion
import dev.npn.core.pathrules.StoragePathTemplate
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.sync.CloudSyncConfig
import dev.npn.core.sync.SyncFacade
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import no_papers_needed.composeapp.generated.resources.*

internal const val DEFAULT_STORAGE_PATH_TEMPLATE = "{doc_date:yyyy}/{title}.pdf"

/** What the Library pane shows. */
internal data class LibrarySettingsState(
    val libraryLocation: String? = null,
    /** The library's cloud folder, for the guide to adding a device. */
    val cloud: CloudSyncConfig = CloudSyncConfig.DISABLED,
    /** The storage path rule's template; an unsaved edit of it shows first. */
    val storagePathTemplate: String = DEFAULT_STORAGE_PATH_TEMPLATE,
    val storagePathEnabled: Boolean = false,
    /** The library's field types, which the template is judged against. */
    val fieldTypes: Map<String, FieldType> = emptyMap(),
    val verification: LibraryVerificationState = LibraryVerificationState(),
)

/**
 * The library check's state: [running] while it walks, [progress] for the count, and [report] once
 * a run ended cleanly (null until one did, and after a failed or cancelled one).
 */
internal data class LibraryVerificationState(
    val running: Boolean = false,
    val progress: LibraryVerificationProgress? = null,
    val report: LibraryVerificationReport? = null,
    /** Whether the open result was just copied, for a confirmation the dialog itself shows. */
    val reportCopied: Boolean = false,
)

/**
 * The Library pane: the storage path rule, the library check and the thumbnail cache. A check that
 * failed is not said here but by [SettingsViewModel], whichever pane is open when it fails.
 */
internal class LibrarySettingsViewModel(
    settings: SettingsRepository,
    private val storagePath: StoragePathFacade,
    private val fieldRegistry: FieldRegistry,
    private val maintenance: MaintenanceFacade,
    private val content: DocContentFacade,
    sync: SyncFacade,
    sink: MessageSink = MessageSink(),
    /** Where a copied report goes; injectable so its success and failure are testable. */
    private val copy: suspend (String) -> Unit = ::copyToClipboard,
) : MessagesViewModel(newViewModelScope(), sink) {
    private val typedTemplate =
        TypedSetting<String>(viewModelScope) { template ->
            reporting(Res.string.common_save_setting_failed) { storagePath.setStoragePathTemplate(template) }
        }

    /** Whether the open check's report was just copied, for the dialog's own confirmation. */
    private val verificationCopied = MutableStateFlow(false)

    /**
     * The library check's live state. The check is the session's own work ([verifyLibrary] starts it
     * there), so it goes on when this screen closes, and its result waits here for the next one.
     */
    private val verification: Flow<LibraryVerificationState> =
        combine(maintenance.verification, verificationCopied) { run, copied ->
            LibraryVerificationState(
                running = run.running,
                progress = run.progress,
                report = run.report,
                reportCopied = copied,
            )
        }

    val state: StateFlow<LibrarySettingsState> =
        combine(
            combine(settings.settings, sync.config, ::Pair),
            storagePath.storagePath,
            typedTemplate.draft,
            fieldRegistry.fields,
            verification,
        ) { (snapshot, cloud), path, template, fields, check ->
            LibrarySettingsState(
                libraryLocation = snapshot.libraryLocation,
                cloud = cloud,
                storagePathTemplate = template ?: path.template ?: DEFAULT_STORAGE_PATH_TEMPLATE,
                storagePathEnabled = path.enabled,
                fieldTypes = fields.associate { it.key to it.type },
                verification = check,
            )
        }.stateIn(
            viewModelScope,
            WhileSubscribedTimeout,
            LibrarySettingsState(libraryLocation = settings.settings.value.libraryLocation),
        )

    /**
     * Edit the library's storage-path template. Each saved value is a journal event every replica
     * keeps, so a keystroke only updates what the screen shows, and the template is saved once
     * typing pauses. Leaving the screen during that pause still saves it. A template whose save
     * failed stays on screen as typed, for the next edit or [setStoragePathEnabled] to save.
     */
    fun setStoragePathTemplate(template: String) = typedTemplate.type(template)

    /**
     * Arm or disarm the storage-path rule. Arming saves the template shown if it expands, and
     * otherwise says why the rule stays off.
     */
    fun setStoragePathEnabled(enabled: Boolean) =
        launchReporting(Res.string.common_save_setting_failed) {
            if (enabled) {
                // Arm the template the screen shows, saved or not: a draft still waiting for its
                // pause, or the default a library without a template is shown. Read here rather than
                // off `state`, which can be stale when nothing is collecting it.
                val template =
                    typedTemplate.draft.value
                        ?: storagePath.storagePath.first().template
                        ?: DEFAULT_STORAGE_PATH_TEMPLATE
                val types = fieldRegistry.current().associate { it.key to it.type }
                val expansion = StoragePathTemplate.expand(template, StoragePathContext.sample(types))
                if (expansion is StoragePathExpansion.Invalid) {
                    message(uiText(Res.string.common_settings_storage_rule_stays_off, expansion.error.text()))
                    return@launchReporting
                }
                storagePath.setStoragePathTemplate(template)
                // Saved: a draft of it, left by a failed save or still waiting for its pause, is done.
                typedTemplate.saved(template)
            }
            storagePath.setStoragePathEnabled(enabled)
        }

    /**
     * Check the library folder against itself, reporting progress in [LibraryVerificationState].
     * Nothing is changed; a cancelled or failed run leaves no report.
     */
    fun verifyLibrary() {
        verificationCopied.value = false
        maintenance.startVerification()
    }

    /** Stop the library check that is running, if any. */
    fun cancelLibraryVerification() {
        if (!maintenance.verification.value.running) return
        maintenance.cancelVerification()
        message(uiText(Res.string.common_settings_verify_cancelled))
    }

    /** Close the library check's result, keeping nothing. */
    fun dismissLibraryVerification() {
        verificationCopied.value = false
        maintenance.clearVerification()
    }

    /** Copy [text] (a rendered library check report) to the system clipboard, and say so. */
    fun copyLibraryVerificationReport(text: String) =
        launchReporting(Res.string.common_settings_verify_copy_failed) {
            copy(text)
            verificationCopied.value = true
            message(uiText(Res.string.common_settings_verify_copied))
        }

    /** Drop all cached thumbnails so they regenerate at the current render quality, and say so. */
    fun clearThumbnailCache() =
        launchReporting(Res.string.common_settings_clear_thumbnails_failed) {
            val cleared = content.clearThumbnailCache()
            message(
                if (cleared > 0) {
                    uiText(Res.plurals.common_settings_thumbnails_cleared, cleared, cleared)
                } else {
                    uiText(Res.string.common_settings_thumbnail_cache_empty)
                },
            )
        }
}
