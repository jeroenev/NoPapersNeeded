package dev.npn.core.sim

import dev.npn.core.fs.BytesFile
import dev.npn.core.fs.OpenFile

/**
 * An open file of the in-memory folder, as a descriptor is one: [node] itself, so it reads on after
 * a rename or a delete, and sees a write in place. Used after it was closed, it fails.
 */
internal class SimOpenFile(
    private val path: String,
    private val node: InMemoryLibraryFileSystem.Node,
    private val hash: suspend (InMemoryLibraryFileSystem.Node) -> String,
    private val onClose: () -> Unit,
) : OpenFile {
    private var closed = false

    override val size: Long get() = node.bytes.size.toLong()

    override fun read(
        position: Long,
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        check(!closed) { "$path is read after it was closed" }
        return BytesFile(node.bytes).read(position, into, offset, length)
    }

    override suspend fun sha256(): String {
        check(!closed) { "$path is hashed after it was closed" }
        return hash(node)
    }

    override fun close() {
        if (!closed) onClose()
        closed = true
    }
}
