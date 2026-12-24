package dev.npn.core.watch

import dev.npn.core.fs.ExternalSource
import kotlinx.coroutines.flow.Flow

/**
 * A PDF file observed in a watched folder. [id] is a stable platform identifier (desktop:
 * absolute path string; android: document uri string) used to remember what was already handled;
 * [size] and [mtimeMillis] make that memory invalidate itself when the file changes.
 */
data class WatchedFolderFile(
    val id: String,
    val name: String,
    val size: Long,
    val mtimeMillis: Long,
    val source: ExternalSource,
) {
    /**
     * Whether the file under this one's [id], now [size] bytes and last modified at [mtimeMillis], is
     * still the file listed: the same size and mtime, the proof a rescan takes. Nothing proves it
     * when the provider reported no mtime (0) for the listing.
     */
    fun unchangedAt(
        size: Long,
        mtimeMillis: Long,
    ): Boolean = this.mtimeMillis != 0L && size == this.size && mtimeMillis == this.mtimeMillis

    /**
     * Whether the file under this one's [id], now [size] bytes and last modified at [mtimeMillis],
     * still holds the bytes imported as [docId]: while it is [unchangedAt] the listing, or, when the
     * listing had no mtime, while its bytes [hash] to [docId], as a file written under its name since
     * can have the same size.
     */
    fun stillHolds(
        docId: String,
        size: Long,
        mtimeMillis: Long,
        hash: () -> String,
    ): Boolean = if (this.mtimeMillis == 0L) hash() == docId else unchangedAt(size, mtimeMillis)
}

/** The size and mtime a watched file has now; mtime 0 where the provider reports none. */
internal data class SourceStat(
    val size: Long,
    val mtimeMillis: Long,
)

/**
 * Whether [WatchedFolder.delete] may remove this file, imported as [docId]; every implementation asks
 * this right before it deletes. The file [stillHolds] the imported bytes, then [libraryHolds] says
 * the library has them, then [stat] finds the file as it was before both. That last look is for a
 * scanner that paused past the quiet window and writes on while the library is asked, which can take
 * as long as reading the document: the import then holds only the start of the scan, and this file
 * is the only whole copy. It is a stat and never a hash, so the library's proof is still fresh.
 * False too for a file gone ([stat] null).
 */
internal suspend fun WatchedFolderFile.mayBeDeleted(
    docId: String,
    stat: () -> SourceStat?,
    hash: () -> String,
    libraryHolds: suspend () -> Boolean,
): Boolean {
    val before = stat() ?: return false
    return stillHolds(docId, before.size, before.mtimeMillis, hash) && libraryHolds() && stat() == before
}

/**
 * A folder outside the library that is polled/watched for PDFs to auto-import (e.g. the output
 * folder of a scanner app). Desktop implements this over java.nio, android over SAF.
 */
interface WatchedFolder {
    /**
     * Non-recursive listing of the PDF files currently in the folder. Empty when the folder is not
     * there; throws when it cannot be listed, for the sweep to log.
     */
    suspend fun listPdfs(): List<WatchedFolderFile>

    /**
     * The last [maxBytes] bytes of [file], which show whether its writer finished it. Throws when the
     * file cannot be read.
     */
    suspend fun readTail(
        file: WatchedFolderFile,
        maxBytes: Int,
    ): ByteArray

    /**
     * Remove [file] from the watched folder (only used when delete-after-import is on), only while
     * it still holds the bytes imported as [docId], or found in the library as it
     * ([WatchedFolderFile.stillHolds]): a file written under its name since was never imported, and
     * is left for the next sweep. And only once [libraryHolds] says the library holds the document,
     * asked after the file's own check (a hash, for one listed with no mtime): the library's file may
     * go meanwhile (another process, a sync tool carrying a delete), and a source deleted after that
     * is the document's last copy. Only a second stat of the file lies between that proof and the
     * delete, as a scanner may write on while the library is asked ([mayBeDeleted]). Returns whether
     * it deleted the file; false for one already gone, or kept. Throws when the file cannot be read
     * or deleted, for the importer to log.
     */
    suspend fun delete(
        file: WatchedFolderFile,
        docId: String,
        libraryHolds: suspend () -> Boolean,
    ): Boolean

    /**
     * Coarse change notifications, best effort. Platforms without file events (android SAF)
     * return an empty flow; the importer's periodic poll covers them.
     */
    fun changes(): Flow<Unit>
}
