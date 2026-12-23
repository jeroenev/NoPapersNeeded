package dev.npn.core.fs

import kotlinx.coroutines.CoroutineDispatcher
import java.io.FileDescriptor
import java.io.FileInputStream

/** An open file whose [descriptor] the platform's own readers (`PdfRenderer`) can take a copy of. */
internal class DescriptorFile(
    private val stream: FileInputStream,
    io: CoroutineDispatcher,
) : ChannelFile(stream.channel, io) {
    val descriptor: FileDescriptor get() = stream.fd

    override fun close() = stream.close()
}
