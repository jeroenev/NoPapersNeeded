package dev.npn.cli

import dev.npn.core.app.SessionDeps
import dev.npn.core.app.jvmSessionDeps
import dev.npn.core.app.openSession
import dev.npn.core.mail.UnsupportedMailTransport
import dev.npn.core.settings.AppDirs
import dev.npn.core.settings.SessionSettings
import dev.npn.core.settings.SettingsRepository
import dev.npn.core.util.NpnLog
import dev.npn.core.util.reason
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.warn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.nio.file.Path

/**
 * A library the app in the background opened, with the same data directories, installation id and
 * settings as the app, so to the library it is the app. Nobody is at it, so it does none of what only
 * the app the user opened does: no cloud sync pass or rclone process, no mail check, and no AI nobody
 * asked for here (automatic vision OCR, enrichment, queued edit runs), which all wait for the app.
 */
internal class OwnSession private constructor(
    val library: OpenLibrary,
    private val deps: SessionDeps,
    private val scope: CoroutineScope,
) {
    /** Close the library and its databases. */
    suspend fun close(log: NpnLog) =
        withContext(NonCancellable) {
            runCatchingCancellable { library.session.close() }
                .onFailure { log.warn("Command line: closing the library failed", it) }
            deps.closeDb()
            scope.cancel()
        }

    companion object {
        /**
         * Open the library at [location], as the settings spell it: the app keys the library's data
         * directories by that text. A failure says why, with what it opened closed again.
         */
        suspend fun open(
            paths: CliPaths,
            settings: SettingsRepository,
            location: String,
            log: NpnLog,
            dispatcher: CoroutineDispatcher,
        ): OwnSession {
            val root = Path.of(location)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val deps =
                jvmSessionDeps(
                    libraryRoot = root,
                    dirs = AppDirs.forLibrary(location, paths.dataDir.toString()),
                    scope = scope,
                    settings = unattended(SessionSettings.from(settings)),
                    installationId = settings.settings.value.installationId,
                    log = log,
                    syncTransport = null,
                    mailTransport = UnsupportedMailTransport,
                )
            var opened = false
            try {
                val session =
                    runCatchingCancellable { openSession(deps) }.getOrElse { failure ->
                        log.warn("Command line: the library did not open", failure)
                        throw CliFailure(Exit.NO_LIBRARY, "The library does not open: ${failure.reason()}")
                    }
                opened = true
                return OwnSession(OpenLibrary(session, root), deps, scope)
            } finally {
                // Failed, or stopped while opening (a handover, a kill): closed all the same.
                @Suppress("SuspendFunInFinallySection") // closeUnopened does its work in NonCancellable itself.
                if (!opened) closeUnopened(deps, scope)
            }
        }

        /**
         * [settings] for a library nobody is at: no AI that nobody asked for here, which waits for
         * the app as for a reached spending limit (the documents OCR reads are still queued for
         * enrichment).
         */
        private fun unattended(settings: SessionSettings) =
            SessionSettings(
                ocrLanguage = settings.ocrLanguage,
                legacyLibrarySettings = settings.legacyLibrarySettings,
                aiConfig = settings.aiConfig,
                holdUnattendedAi = true,
            )

        private suspend fun closeUnopened(
            deps: SessionDeps,
            scope: CoroutineScope,
        ) = withContext(NonCancellable) {
            deps.closeDb()
            scope.cancel()
        }
    }
}
