package dev.npn.core.fs

/**
 * A file held open for reading at any position, so a PDF is read where it is needed instead of into
 * memory whole ([LibraryFileSystem.openFile]).
 *
 * It stays the file that was opened: moved, deleted or replaced by a rename, it reads on as it was.
 * Written over in place it reads the new bytes, so whoever makes something of a document's bytes
 * opens it through [withDocument], which checks for that.
 *
 * [read] blocks, as the PDF libraries that call it do, and may be called from several threads.
 */
interface OpenFile : AutoCloseable {
    /** The file's size in bytes now. */
    val size: Long

    /**
     * Read up to [length] bytes from [position] on into [into], starting at [offset], and return how
     * many were read: at least one, or -1 when [position] is at or past the end.
     */
    fun read(
        position: Long,
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    /** SHA-256 of the bytes the file holds now, lowercase hex, read as a stream. */
    suspend fun sha256(): String
}

/** Bytes already in memory as an [OpenFile], for what never was a file: a PDF just made, a test's. */
class BytesFile(
    private val bytes: ByteArray,
) : OpenFile {
    override val size: Long get() = bytes.size.toLong()

    override fun read(
        position: Long,
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (position >= bytes.size) return -1
        val start = position.toInt()
        val count = minOf(length, bytes.size - start)
        bytes.copyInto(into, offset, start, start + count)
        return count
    }

    override suspend fun sha256(): String = sha256Bytes(bytes)

    override fun close() = Unit
}
