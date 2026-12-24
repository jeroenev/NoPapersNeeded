package dev.npn.core.fs

import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Buffer for streaming a file's bytes, so a copy or a hash never holds a whole PDF in memory. */
internal const val STREAM_BUFFER_SIZE = 64 * 1024

/** SHA-256 of the rest of this stream, lowercase hex. The caller closes the stream. */
internal fun InputStream.sha256Hex(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(STREAM_BUFFER_SIZE)
    var read = read(buffer)
    while (read >= 0) {
        digest.update(buffer, 0, read)
        read = read(buffer)
    }
    return digest.digest().toHexLower()
}

/** Hand the rest of this stream to [sink] chunk by chunk. The caller closes the stream. */
internal fun InputStream.pipeTo(sink: (ByteArray, Int) -> Unit) {
    val buffer = ByteArray(STREAM_BUFFER_SIZE)
    var read = read(buffer)
    while (read >= 0) {
        if (read > 0) sink(buffer, read)
        read = read(buffer)
    }
}

/** A stream that hands what is written to it to this sink in chunks; closing it hands over the last one. */
internal fun ((ByteArray, Int) -> Unit).asOutputStream(): OutputStream {
    val sink = this
    val chunks =
        object : OutputStream() {
            override fun write(byte: Int) = sink(byteArrayOf(byte.toByte()), 1)

            override fun write(
                bytes: ByteArray,
                offset: Int,
                length: Int,
            ) = sink(if (offset == 0) bytes else bytes.copyOfRange(offset, offset + length), length)
        }
    return BufferedOutputStream(chunks, STREAM_BUFFER_SIZE)
}
