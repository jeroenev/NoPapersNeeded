package dev.npn.core.xmp

import dev.npn.core.fs.OpenFile

/**
 * Platform bridge that moves raw XMP metadata bytes and document-info fields in and out of a
 * PDF. Implementations use PDFBox (desktop) / pdfbox-android (Android); no XMP generation or
 * parsing happens here (that is [XmpSerializer]/[XmpParser]'s job) - these only carry the raw
 * packet and set doc-info `Keywords`/`Title`.
 *
 * This is a plain interface, not an `expect`, so [BakeService] and tests can depend on it and
 * fakes can be substituted freely. Neither function closes the file it is given.
 */
interface PdfXmpIO {
    /** Return the raw XMP packet embedded in [pdf], or null if there is none. */
    suspend fun readXmp(pdf: OpenFile): String?

    /**
     * Write a new PDF to [sink], in chunks (the buffer and how much of it is filled) and never held
     * in memory whole: [xmp] set as the metadata stream, doc-info `Keywords` set to
     * [keywords] joined by ", " (omitted when empty) and doc-info `Title` set to [title]
     * (omitted when null). Must throw on invalid PDF
     * input. What [sink] throws stops the write and is rethrown.
     */
    suspend fun writeBaked(
        pdf: OpenFile,
        xmp: String,
        keywords: List<String>,
        title: String?,
        sink: (ByteArray, Int) -> Unit,
    )
}
