package dev.npn.core.fs

import dev.npn.core.util.runCatchingCancellable

/** The open [file] of the document [docId], whose bytes hashed to it when it was opened ([openDocument]). */
internal class DocumentFile(
    val file: OpenFile,
    private val fs: LibraryFileSystem,
    private val relPath: String,
    private val docId: String,
    /** The stat [relPath] had before it was opened. */
    private val proof: FileMeta?,
) : AutoCloseable {
    /**
     * What [block] makes of [file], or null when the file did not hold the document's bytes to its
     * end. A failure of [block] is the document's and rethrown, unless the file changed under it.
     */
    suspend fun <T : Any> read(block: suspend (OpenFile) -> T?): T? {
        val made = runCatchingCancellable { block(file) }
        return if (stillHolds()) made.getOrThrow() else null
    }

    /**
     * Whether what was read from [file] until now were the document's bytes: the path still has the
     * stat it had before the file was opened and hashed, or, where that changed (moved, replaced,
     * written over), the open file still hashes to the document.
     */
    private suspend fun stillHolds(): Boolean =
        (proof != null && fs.stat(relPath) == proof) ||
            runCatchingCancellable { file.sha256() == docId }.getOrDefault(false)

    override fun close() = file.close()
}

/**
 * Open the file at [relPath] when its bytes hash to [docId]; null when the file there holds other
 * bytes, written over or replaced since the index last looked. A file that cannot be read throws, as
 * [LibraryFileSystem.openFile] does, so a caller still tells it from one that is not the document's.
 *
 * The file can be written over once it is open, so whatever is kept of it is made in
 * [DocumentFile.read], which checks for that. [withDocument] is the two in one.
 */
internal suspend fun LibraryFileSystem.openDocument(
    relPath: String,
    docId: String,
): DocumentFile? {
    val proof = stat(relPath)
    val file = openFile(relPath)
    var opened: DocumentFile? = null
    try {
        if (file.sha256() == docId) opened = DocumentFile(file, this, relPath, docId, proof)
    } finally {
        if (opened == null) file.close()
    }
    return opened
}

/**
 * What [block] makes of the document [docId]'s file at [relPath] ([DocumentFile.read]); null when the
 * file there does not hold the document's bytes, or did not to the end of [block]. Whatever is made of
 * a document's bytes and kept as its own (its thumbnail, page count, OCR text, a bake) is made here. A
 * file that cannot be opened throws, as [openDocument] does.
 */
internal suspend fun <T : Any> LibraryFileSystem.withDocument(
    relPath: String,
    docId: String,
    block: suspend (DocumentFile) -> T?,
): T? = openDocument(relPath, docId)?.use { document -> document.read { block(document) } }
