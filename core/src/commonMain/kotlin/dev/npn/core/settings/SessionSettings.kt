package dev.npn.core.settings

import dev.npn.core.ai.AiConfig
import dev.npn.core.model.systemLanguage
import dev.npn.core.ocr.OcrLanguages

/**
 * The device settings a session reads while it runs. Each is read at the moment it is needed (the
 * OCR language for each document, the AI endpoint on every call), so a change applies without
 * reopening the library.
 */
class SessionSettings(
    val ocrLanguage: suspend () -> String,
    /** What this device kept as settings for library behaviour, adopted by a library that has none. */
    val legacyLibrarySettings: suspend () -> LegacyLibrarySettings = { LegacyLibrarySettings() },
    val aiConfig: suspend () -> AiConfig = { AiConfig.DISABLED },
    /** [aiConfig] as far as it is known without its key, which can wait for the user to unlock their keyring. */
    val aiConfigWithoutKey: suspend () -> AiConfig = aiConfig,
    /**
     * Whether this process spends nothing on AI that nobody asked it for here: no automatic vision
     * OCR, no enrichment drain, no queued edit run, each waiting as for a reached spending limit.
     * The desktop app run in the background for its command line holds it; the app does not.
     */
    val holdUnattendedAi: Boolean = false,
) {
    companion object {
        /**
         * The session's view of [settings], the one both apps open their libraries with.
         *
         * [systemLanguage] is the platform's current language, read on every call because it
         * changes while the app runs; it is also what the app's language picker sets, so it stands
         * for the app language wherever the user picked none.
         */
        fun from(
            settings: SettingsRepository,
            systemLanguage: () -> String = ::systemLanguage,
            holdUnattendedAi: Boolean = false,
        ): SessionSettings =
            SessionSettings(
                ocrLanguage = { OcrLanguages.effective(settings.settings.value.ocrLanguage, systemLanguage()) },
                legacyLibrarySettings = settings::legacyLibrarySettings,
                aiConfig = { settings.withApiKey().toAiConfig(systemLanguage()) },
                aiConfigWithoutKey = { settings.settings.value.toAiConfig(systemLanguage()) },
                holdUnattendedAi = holdUnattendedAi,
            )
    }
}
