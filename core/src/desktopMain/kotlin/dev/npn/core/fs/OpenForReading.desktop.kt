package dev.npn.core.fs

import kotlinx.coroutines.CoroutineDispatcher
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Through java.nio, never `java.io`: on Windows a `FileInputStream` or `RandomAccessFile` keeps its
 * file from being moved or deleted while it is open, and a channel does not.
 */
internal actual fun openForReading(
    path: Path,
    io: CoroutineDispatcher,
): OpenFile = ChannelFile(FileChannel.open(path, StandardOpenOption.READ), io)
