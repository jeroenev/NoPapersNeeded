package dev.npn.app.platform

/**
 * A document's bytes, or its baked copy's, read when the platform needs them and chunk by chunk,
 * never whole in memory: for a print job, a share or an export.
 */
fun interface DocumentSource {
    /**
     * Stream the bytes into [sink]; false when they turned out not to be the document's (or could not
     * be read), and what [sink] got must be thrown away. A [sink] that throws stops the read.
     */
    suspend fun stream(sink: (ByteArray, Int) -> Unit): Boolean
}
