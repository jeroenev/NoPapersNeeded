package dev.npn.core.fs

import kotlinx.coroutines.CoroutineDispatcher
import java.io.FileInputStream
import java.nio.file.Path

internal actual fun openForReading(
    path: Path,
    io: CoroutineDispatcher,
): OpenFile = DescriptorFile(FileInputStream(path.toFile()), io)
