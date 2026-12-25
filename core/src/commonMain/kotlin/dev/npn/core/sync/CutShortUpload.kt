package dev.npn.core.sync

import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.PdfEnd
import dev.npn.core.fs.Sha256Digest
import dev.npn.core.fs.toHexLower

/**
 * Whether [part], whose SHA-256 is [partHash], is what an upload of the document [docId] cut short
 * leaves on a remote that writes in place: shorter than the library file at [relPath], byte for byte
 * its start, and not ending as a PDF does. The file must hold [docId] whole, by the same read, so
 * every byte of [part] is proven to be in the library.
 *
 * The end counts because an incremental save (a signature, a form filled in) appends to a PDF: the
 * version before it is the exact start of the one after, and a document of its own. A part cut within
 * [PdfEnd.TAIL_BYTES] of an earlier version's end is taken for one too, and so is kept.
 */
internal suspend fun LibraryFileSystem.startsWithPart(
    relPath: String,
    docId: String,
    part: RemoteEntry,
    partHash: String,
): Boolean {
    val whole = Sha256Digest()
    val start = Sha256Digest()
    var tail = ByteArray(0)
    var read = 0L
    readChunked(relPath) { bytes, length ->
        whole.update(bytes, 0, length)
        val inPart = (part.size - read).coerceIn(0L, length.toLong()).toInt()
        if (inPart > 0) {
            start.update(bytes, 0, inPart)
            val last = tail + bytes.copyOfRange(maxOf(0, inPart - PdfEnd.TAIL_BYTES), inPart)
            tail = last.copyOfRange(maxOf(0, last.size - PdfEnd.TAIL_BYTES), last.size)
        }
        read += length
    }
    return read > part.size &&
        start.digest().toHexLower() == partHash &&
        whole.digest().toHexLower() == docId &&
        !PdfEnd.isIn(tail)
}
