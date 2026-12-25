package dev.npn.core.watch

import dev.npn.core.app.ImportOutcome
import dev.npn.core.app.ImportTally
import dev.npn.core.app.IngestFacade
import dev.npn.core.fs.PdfEnd
import dev.npn.core.util.EpochClock
import dev.npn.core.util.NpnLog
import dev.npn.core.util.Sensitive.Kind.DOCUMENT
import dev.npn.core.util.SystemEpochClock
import dev.npn.core.util.runCatchingCancellable
import dev.npn.core.util.runLogged
import dev.npn.core.util.sensitive
import dev.npn.core.util.warn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Auto-imports PDFs from a [WatchedFolder] through the library's [IngestFacade]. Import goes
 * through the normal ingest path, so parts are hash-deduped and OCR is queued/kicked automatically.
 *
 * Handled files are remembered in memory by (id, size, mtime) so repeated polls do not re-stage
 * and re-hash the same bytes; a fresh importer (e.g. a background worker run) simply relies on
 * the session's hash dedup instead. With delete-after-import on, a file listed with no mtime (a
 * provider may report 0) is not remembered, as its size alone would also cover a file written under
 * its name since: one kept because it no longer held the imported bytes is imported at the next
 * sweep. Files modified less than [minQuietMillis] ago are skipped — a scanner may still be writing
 * them — and picked up by a later sweep. So is a file that does not end as a PDF does ([PdfEnd]): a
 * scanner writing page by page can pause for longer than that. One left alone for [minUnendedMillis]
 * is imported as it is, a damaged PDF that may still open, but never deleted: its writer may still
 * have it open, and what that writes to a deleted file is lost. Failures are retried up to
 * [maxAttempts] times; a cancelled import is not a failure and costs no attempt.
 *
 * Sweeps never overlap: every one runs under [sweepLock], which also guards the memory above. A
 * host running several importers over one folder (the continuous one plus an on-demand sweep)
 * passes them all the same lock, so the same file is never imported twice at once.
 *
 * A folder [inLibrary] (the library folder, or one inside it; see [liesInLibrary]) is never swept:
 * its files are the library's own, which the rescan indexes, and one the import found to be a
 * document's would be deleted as that document's duplicate. Asked before every sweep, as the folder
 * or the library may be moved meanwhile.
 */
class WatchedFolderImporter(
    private val ingest: IngestFacade,
    private val folder: WatchedFolder,
    private val deleteAfterImport: suspend () -> Boolean,
    private val log: NpnLog = NpnLog.None,
    private val sweepLock: Mutex = Mutex(),
    private val clock: EpochClock = SystemEpochClock,
    private val minQuietMillis: Long = DEFAULT_MIN_QUIET_MS,
    private val minUnendedMillis: Long = DEFAULT_MIN_UNENDED_MS,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val inLibrary: suspend () -> Boolean = { false },
) {
    private val completed = HashSet<String>()
    private val attempts = HashMap<String, Int>()

    /** Whether the last sweep found the folder in the library, so that is logged once, not every poll. */
    private var skippedInLibrary = false

    /**
     * One sweep: list, import what is new and stable, optionally delete consumed sources; nothing
     * for a folder [inLibrary].
     */
    suspend fun scanOnce(): ImportTally =
        sweepLock.withLock {
            val skip = inLibrary()
            if (skip && !skippedInLibrary) log.warn("The watched folder is in the library; it is not swept")
            skippedInLibrary = skip
            if (skip) ImportTally() else sweep()
        }

    private suspend fun sweep(): ImportTally {
        var tally = ImportTally()
        val now = clock.nowMillis()
        for (file in folder.listPdfs()) {
            val listed = "${file.id}|${file.size}|${file.mtimeMillis}"
            val skip = shouldSkip(listed, file, now)
            val ended = !skip && hasEnd(file)
            // Remembered apart from the file with its end: a writer that reserved the size first, in a
            // folder that reports no mtime, finishes it with nothing else to show for it.
            val key = if (ended) listed else "$listed|unended"
            val waits = !ended && (now - file.mtimeMillis < minUnendedMillis || isHandled(key))
            if (skip || waits) continue

            // Only a closed session throws; that counts as a failed attempt like any other.
            val attempt =
                runCatchingCancellable { import(file, stays = !ended || !deleteAfterImport()) }
                    .onFailure { log.warn("Watched folder import of ${sensitive(file.name, DOCUMENT)} failed", it) }
            val outcome = attempt.getOrNull()
            if (attempt.isSuccess && outcome == null) {
                // The user removed its document: handled, and nothing to count.
                completed.add(key)
            } else {
                tally += outcome
                settle(file, key, outcome, ended)
            }
        }
        return tally
    }

    /** What follows an import of [file] that came to [outcome], null for one that threw. */
    private suspend fun settle(
        file: WatchedFolderFile,
        key: String,
        outcome: ImportOutcome?,
        ended: Boolean,
    ) {
        when (outcome) {
            is ImportOutcome.Imported -> {
                consume(file, key, outcome.docId, ended)
            }

            is ImportOutcome.Duplicate -> {
                consume(file, key, outcome.existingDocId, ended)
            }

            is ImportOutcome.Failed, null -> {
                attempts[key] = (attempts[key] ?: 0) + 1
                if (outcome != null) {
                    val document = sensitive(file.name, DOCUMENT)
                    log.warn("Watched folder import of $document failed: ${outcome.reason}")
                }
            }
        }
    }

    /**
     * Import [file]; null when it [stays] in the folder and the user removed its document. Every new
     * importer (a restart, a background run) reads a file that stays again, which must not undo a trash
     * or a delete; a file that goes once imported is there because somebody put it there since.
     */
    private suspend fun import(
        file: WatchedFolderFile,
        stays: Boolean,
    ): ImportOutcome? =
        if (stays) {
            ingest.importPdfUnlessRemoved(file.source, file.name)
        } else {
            ingest.importPdf(file.source, file.name)
        }

    /** Already handled, retried out, or possibly still being written (empty / freshly modified). */
    private fun shouldSkip(
        key: String,
        file: WatchedFolderFile,
        now: Long,
    ): Boolean = isHandled(key) || file.size <= 0L || now - file.mtimeMillis < minQuietMillis

    private fun isHandled(key: String): Boolean = key in completed || (attempts[key] ?: 0) >= maxAttempts

    /** Whether [file] ends as a complete PDF does; one that cannot be read is not known to. */
    private suspend fun hasEnd(file: WatchedFolderFile): Boolean =
        runCatchingCancellable { PdfEnd.isIn(folder.readTail(file, PdfEnd.TAIL_BYTES)) }
            .onFailure { log.warn("Reading the end of ${sensitive(file.name, DOCUMENT)} failed", it) }
            .getOrDefault(false)

    /**
     * Remember [file] as handled, and, when it has [ended], delete it when asked to while it holds
     * [docId]'s bytes. A file listed with no mtime that was to be deleted is not remembered: its key
     * would also cover a file of the same size written under its name since, which the delete kept
     * for the next sweep.
     */
    private suspend fun consume(
        file: WatchedFolderFile,
        key: String,
        docId: String,
        ended: Boolean,
    ) {
        val delete = ended && deleteAfterImport()
        if (file.mtimeMillis != 0L || !delete) completed.add(key)
        if (delete) {
            log.runLogged("Deleting ${sensitive(file.name, DOCUMENT)} from the watched folder after import") {
                // The library file may have gone while the import ran (deleted or moved out from
                // outside): the source is then the document's last copy, and stays. Proved last,
                // right before the delete.
                // Its end is asked for again: with no mtime, an unfinished scan written under the name
                // before the import read it would otherwise pass for the finished file listed.
                if (hasEnd(file)) folder.delete(file, docId) { ingest.holdsDocument(docId) }
            }
        }
    }

    /**
     * Continuous mode: one loop that sweeps on a periodic poll (the first at once) and on the
     * platform's change events, for platforms and syncs that have them. A change waits out the
     * quiet window first, since the file is likely still being written. Requests that arrive while
     * a sweep (or its wait) runs are merged into one more sweep, due when the latest-due of them
     * asked: a burst of events costs at most one extra pass rather than one each, and a poll never
     * cuts a change's wait short, which would sweep before its file had gone quiet and skip it.
     *
     * [timeSource] measures the waits; a test passes its scheduler's to run them in virtual time.
     */
    fun start(
        scope: CoroutineScope,
        pollIntervalMillis: Long = DEFAULT_POLL_INTERVAL_MS,
        timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    ): Job =
        scope.launch {
            // When the next sweep is due, the latest any request since the last one asked for; null
            // while none is asked for.
            val due = MutableStateFlow<ComparableTimeMark?>(null)

            fun request(waitMillis: Long) {
                val at = timeSource.markNow() + waitMillis.milliseconds
                due.update { pending -> if (pending != null && pending > at) pending else at }
            }
            // Change events are best effort: a watch the platform cannot give (the JVM's watch service
            // out of inotify instances) is logged, and the poll below sweeps on without it.
            launch {
                log.runLogged("Watching the folder for changes") {
                    folder.changes().collect { request(minQuietMillis + CHANGE_SETTLE_MS) }
                }
            }
            launch {
                while (true) {
                    request(0L)
                    delay(pollIntervalMillis)
                }
            }
            while (true) {
                val at = due.filterNotNull().first()
                // Taken whole: a request from here on is for the sweep after this one.
                if (!due.compareAndSet(at, null)) continue
                delay(-at.elapsedNow())
                log.runLogged("Watched folder sweep") { scanOnce() }
            }
        }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 60_000L
        const val DEFAULT_MIN_QUIET_MS = 2_000L

        /** A file that does not end as a PDF is imported as it is once left alone this long. */
        const val DEFAULT_MIN_UNENDED_MS = 600_000L
        const val DEFAULT_MAX_ATTEMPTS = 3
        private const val CHANGE_SETTLE_MS = 1_000L
    }
}
