package dev.npn.core.fs

/**
 * The marker a complete PDF ends with. A file still being written lacks it, however long its writer
 * pauses, though so does a damaged PDF that still opens.
 */
internal object PdfEnd {
    /** Readers look for the marker within the last 1024 bytes, as Acrobat does. */
    const val TAIL_BYTES = 1024

    private const val MARKER = "%%EOF"

    /** Whether [tail], a file's last [TAIL_BYTES] bytes, has the marker. */
    fun isIn(tail: ByteArray): Boolean = tail.decodeToString().contains(MARKER)
}
