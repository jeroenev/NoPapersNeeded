package dev.npn.core.fs

import java.io.ByteArrayOutputStream

/** Everything [write] hands its sink, in one array. */
internal suspend fun collected(write: suspend (sink: (ByteArray, Int) -> Unit) -> Unit): ByteArray =
    ByteArrayOutputStream().also { out -> write { bytes, length -> out.write(bytes, 0, length) } }.toByteArray()

/** Everything [stream] hands its sink, or null when it says that must be thrown away. */
internal suspend fun collectedIfWhole(stream: suspend (sink: (ByteArray, Int) -> Unit) -> Boolean): ByteArray? {
    var whole = false
    return collected { whole = stream(it) }.takeIf { whole }
}
