package dev.npn.core.fs

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Whether every device that may open the library reads what a build listing `keep-v1` reads: the keep
 * store ([KeepStore]) and the `doc-undelete` op ([dev.npn.core.journal.JournalOp.DocUndelete]). This
 * device writes either only while it [isOpen].
 *
 * One per session, made before anything that asks it and handed to each by its constructor. It is
 * shut until [dev.npn.core.app.KeepGate], which alone opens it, has read every device's records, so
 * a writer that asks early writes neither.
 */
internal class KeepCapability(
    open: Boolean = false,
) {
    private val state = MutableStateFlow(open)

    val isOpen: Boolean get() = state.value

    /** What the gate found when it last read the devices' records. */
    fun update(open: Boolean) {
        state.value = open
    }
}
