package dev.npn.desktop

import dev.npn.core.app.LibrarySession
import dev.npn.core.util.NpnLog
import dev.npn.core.util.info
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The run the packaging build makes to record the JDK AOT cache (`trainAotCache`, DEVELOPMENT.md):
 * the app starts on a copy of the demo library, and closes itself once its first screen has settled,
 * so the cache holds what a start with a library open loads. The build sets the property, under the
 * name Compose's own AOT modes use; no installed app has it.
 */
internal object AotTraining {
    val active: Boolean get() = System.getProperty("compose.aot.training-run") == "true"

    /** What the first screen gets to load its rows and draw their thumbnails, and the JVM to profile it. */
    private val SETTLE = 8.seconds

    /**
     * [open] the library, let its screen settle, then [close] the window as the user would. The window
     * opens it too, whichever asks first, but only shows a failure; here one ends the run, with its
     * reason in [log]. A run that never gets a library does not end, and the build's time limit fails
     * it: a cache recorded then would be used and look right, but miss most of what a start loads.
     */
    suspend fun run(
        open: suspend () -> Unit,
        session: StateFlow<LibrarySession?>,
        log: NpnLog,
        close: () -> Unit,
        settle: Duration = SETTLE,
    ) {
        open()
        session.first { it != null }
        log.info("AOT training: the library is open")
        delay(settle)
        log.info("AOT training: closing the window")
        close()
    }
}
