package dev.npn.core.fs

import java.io.InputStream

/**
 * What this stream over a file of [size] bytes holds from [maxBytes] before that size on: skipped to,
 * which seeks where the stream can and reads where it cannot (a content provider's pipe). Empty when
 * the file is shorter by now.
 */
internal fun InputStream.readTail(
    size: Long,
    maxBytes: Int,
): ByteArray {
    var left = size - maxBytes
    while (left > 0) {
        val skipped = skip(left)
        // A skip may do nothing before the end: one byte read tells the two apart.
        if (skipped <= 0 && read() < 0) return ByteArray(0)
        left -= maxOf(skipped, 1)
    }
    return readBytes()
}
