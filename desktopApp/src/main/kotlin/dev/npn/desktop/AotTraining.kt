package dev.npn.desktop

import dev.npn.core.app.LibrarySession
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
     * Wait for the library, let its screen settle, then [close] the window as the user would. Without
     * a library the run does not end, and the build's time limit fails it: a cache recorded then would
     * be used and look right, but miss most of what a start loads.
     */
    suspend fun run(
        session: StateFlow<LibrarySession?>,
        close: () -> Unit,
        settle: Duration = SETTLE,
    ) {
        session.first { it != null }
        delay(settle)
        close()
    }
}
