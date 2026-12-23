package dev.npn.core.fs

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path

/**
 * An [OpenFile] over [channel]. Every read names its position, so readers share no cursor; nothing is
 * memory-mapped, as a file another program cuts short under a mapping would crash the process.
 */
internal open class ChannelFile(
    private val channel: FileChannel,
    private val io: CoroutineDispatcher,
) : OpenFile {
    override val size: Long get() = channel.size()

    override fun read(
        position: Long,
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int = channel.read(ByteBuffer.wrap(into, offset, length), position)

    override suspend fun sha256(): String =
        withContext(io) {
            val digest = Sha256Digest()
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            var position = 0L
            var read = read(position, buffer, 0, buffer.size)
            while (read >= 0) {
                digest.update(buffer, 0, read)
                position += read
                read = read(position, buffer, 0, buffer.size)
            }
            digest.digest().toHexLower()
        }

    override fun close() = channel.close()
}

/**
 * Open the file at [path] for reading, sharing it as far as the platform allows: other programs, and
 * the app itself, can still move, replace and delete it.
 */
internal expect fun openForReading(
    path: Path,
    io: CoroutineDispatcher,
): OpenFile
