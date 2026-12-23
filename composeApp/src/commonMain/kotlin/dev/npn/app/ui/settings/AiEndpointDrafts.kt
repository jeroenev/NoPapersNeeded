package dev.npn.app.ui.settings

import dev.npn.app.ui.common.MessageSink
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.settings.SettingsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import no_papers_needed.composeapp.generated.resources.*

/**
 * The device settings typed into a text field ([AiEndpointDrafts.type]). Saving one writes the whole
 * settings file, so what is typed waits as a draft until typing pauses.
 */
internal enum class TextSetting(
    val with: (SettingsSnapshot, String) -> SettingsSnapshot,
) {
    AI_BASE_URL({ snapshot, value -> snapshot.copy(aiBaseUrl = value) }),
    AI_API_KEY({ snapshot, value -> snapshot.copy(aiApiKey = value) }),
    AI_MODEL({ snapshot, value -> snapshot.copy(aiModel = value) }),
}

/**
 * What is typed into the AI endpoint's fields and not saved yet ([TypedSetting]). The screen's, not
 * the AI pane's: a problem report asked for in the About pane names the model as typed, and scrubs
 * the key and the address as typed.
 */
internal class AiEndpointDrafts(
    private val settings: SettingsRepository,
    scope: CoroutineScope,
    sink: MessageSink,
) {
    private val typedText: Map<TextSetting, TypedSetting<String>> =
        TextSetting.entries.associateWith { setting ->
            TypedSetting(scope) { value ->
                sink.reporting(Res.string.common_save_setting_failed) { settings.edit { setting.with(it, value) } }
            }
        }

    /** This device's settings with what is typed and not saved yet in place of the saved values. */
    val shown: Flow<SettingsSnapshot> =
        combine(
            settings.settings,
            combine(typedText.map { (setting, typed) -> typed.draft.map { setting to it } }) { it.toList() },
        ) { snapshot, drafts -> snapshot.withTyped(drafts) }

    /**
     * The settings as the screen shows them, typed values included, for a request made from it. Waits
     * for the saved key to be read ([SettingsRepository.withApiKey]).
     */
    suspend fun current(): SettingsSnapshot = over(settings.withApiKey())

    /** [snapshot] with what is typed into each field right now in place of the saved values. */
    fun over(snapshot: SettingsSnapshot): SettingsSnapshot =
        snapshot.withTyped(typedText.map { (setting, typed) -> setting to typed.draft.value })

    fun type(
        setting: TextSetting,
        value: String,
    ) = typedText.getValue(setting).type(value)

    fun doneTyping(setting: TextSetting) = typedText.getValue(setting).flush()

    /** Drop what was typed into the field of [setting], unsaved. */
    fun discard(setting: TextSetting) = typedText.getValue(setting).discard()
}

/** This snapshot with each typed value of [drafts] in place of the saved one. */
private fun SettingsSnapshot.withTyped(drafts: List<Pair<TextSetting, String?>>): SettingsSnapshot =
    drafts.fold(this) { snapshot, (setting, typed) -> typed?.let { setting.with(snapshot, it) } ?: snapshot }
