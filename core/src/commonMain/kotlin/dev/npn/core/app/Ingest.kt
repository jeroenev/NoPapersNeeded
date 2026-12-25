package dev.npn.core.app

import dev.npn.core.fs.ExternalSource
import dev.npn.core.index.IndexProgress
import dev.npn.core.index.ScanReport
import kotlinx.coroutines.flow.Flow

/**
 * Getting documents into the library: imports, rescans, and their progress/reporting.
 *
 * An import that cannot add the file returns [ImportOutcome.Failed]; it throws only when the session
 * is closed.
 */
interface IngestFacade {
    val scanProgress: Flow<IndexProgress?> // null when idle

    val lastScanReport: Flow<ScanReport?>

    suspend fun rescan(): ScanReport

    suspend fun importPdf(
        source: ExternalSource,
        suggestedName: String,
    ): ImportOutcome

    /**
     * [importPdf] for a source that stays where it is and is read again on its own (a file kept in the
     * watched folder), not one a person chose just now: null, with nothing imported, when its bytes are
     * a document the user trashed or deleted, whose removal wins.
     */
    suspend fun importPdfUnlessRemoved(
        source: ExternalSource,
        suggestedName: String,
    ): ImportOutcome?

    /**
     * Import PDF bytes already in memory, through the same staging, hashing, duplicate and journal
     * path as [importPdf]; no file is written into the library outside the importer. A hidden
     * document's bytes bring it back, as for any import. Email does not come this way: its own path
     * leaves a document the user trashed or deleted removed.
     */
    suspend fun importPdfBytes(
        bytes: ByteArray,
        suggestedName: String,
    ): ImportOutcome

    suspend fun importImagesAsPdf(
        images: List<ByteArray>,
        suggestedName: String,
    ): ImportOutcome

    /**
     * Whether the library shows [docId] with its file holding its bytes now: what a source may be
     * deleted after an import on, as the library file may have gone since the import placed it.
     */
    suspend fun holdsDocument(docId: String): Boolean
}

sealed interface ImportOutcome {
    /**
     * The file is [docId]'s in the library now: a new document, or one the library had but did not
     * show (trashed, deleted or missing), brought back with its metadata.
     */
    data class Imported(
        val docId: String,
        val relPath: String,
    ) : ImportOutcome

    /** A document the library shows holds these bytes already; nothing was added. */
    data class Duplicate(
        val existingDocId: String,
        val existingPath: String,
    ) : ImportOutcome

    /** The file did not become a document; see [reason]. */
    data class Failed(
        val reason: ImportFailure,
    ) : ImportOutcome
}

/**
 * What a batch of imports came to: how many files became documents, were already in the library,
 * or failed. The one tally every importer keeps: the picker and a drop ([importAll]), a share, the
 * watched folder.
 */
data class ImportTally(
    val imported: Int = 0,
    val duplicates: Int = 0,
    val failed: Int = 0,
) {
    /** How many imports were attempted. */
    val total: Int get() = imported + duplicates + failed

    /** This tally with [outcome] counted. Null is an import that threw, which failed as well. */
    operator fun plus(outcome: ImportOutcome?): ImportTally =
        when (outcome) {
            is ImportOutcome.Imported -> copy(imported = imported + 1)
            is ImportOutcome.Duplicate -> copy(duplicates = duplicates + 1)
            is ImportOutcome.Failed, null -> copy(failed = failed + 1)
        }
}

/**
 * Import each of [sources] (a file and the name to give it) as a PDF, one after the other, and
 * tally what became of them. Like [IngestFacade.importPdf], it throws only when the session closes.
 */
suspend fun IngestFacade.importAll(sources: List<Pair<ExternalSource, String>>): ImportTally =
    sources.fold(ImportTally()) { tally, (source, name) -> tally + importPdf(source, name) }

/** Why an import added nothing. The underlying cause, if any, is in the session log. */
enum class ImportFailure {
    /** The file has no bytes, so it has no document identity. */
    EMPTY_FILE,

    /** The images could not be made into a PDF. */
    UNREADABLE_IMAGES,

    /** The file could not be copied into the library: unreadable, gone, or the library refused it. */
    COPY_FAILED,

    /**
     * The file is an earlier version of a document in the library, whose bytes a bake replaced, and
     * the library does not show that document (it is in the trash, deleted or missing). The file
     * is left where it was.
     */
    SUPERSEDED,
}
