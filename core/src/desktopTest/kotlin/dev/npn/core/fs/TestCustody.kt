package dev.npn.core.fs

import dev.npn.core.util.EpochClock
import dev.npn.core.util.SystemEpochClock

/**
 * The [DocumentCustody] of the installation `test-installation` over [fs], which writes the keep store
 * when it [keeps] and notes no operation: what a crash cuts short is left to the rescan.
 */
internal fun custodyOver(
    fs: LibraryFileSystem,
    keeps: Boolean = false,
    clock: EpochClock = SystemEpochClock,
): DocumentCustody = DocumentCustody(fs, "test-installation", KeepCapability(keeps), clock = clock)
