package dev.npn.core.app

import dev.npn.core.db.DocumentEntity
import dev.npn.core.fs.FileMeta
import dev.npn.core.fs.LibraryFileSystem
import dev.npn.core.fs.OpenFile
import dev.npn.core.index.heldDocumentStat
import dev.npn.core.pdf.PdfDocumentHandle
import dev.npn.core.pdf.PdfEngine
import dev.npn.core.pdf.RenderGate
import dev.npn.core.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration

/**
 * The documents a viewer is paging through, each kept open between its pages, so turning a page
 * reads that page and neither the whole file nor its structure again.
 *
 * - **Whose pages.** A document is opened only while its file is proven to hold its bytes, by the
 *   index's standard ([heldDocumentStat]), and a page is drawn from it only while the file at the
 *   document's path still has the stat it was proven by. So a file moved, trashed, baked in place,
 *   replaced or written over is closed at the next page, and opened again from where the document's
 *   row says it is now, if it is there. A file changed while a page is drawn is hashed before that
 *   page counts as the document's.
 * - **Concurrency.** The PDF libraries take one call at a time per document, so its pages take turns,
 *   first asked first drawn, before they take a permit of the [renderGate]: a page that waits for its
 *   document keeps no other document's from being drawn. The permit covers opening the document too,
 *   as the desktop parses it then.
 * - **How long.** At most [MAX_OPEN] stay open, the ones viewed last, which covers a document and its
 *   neighbours in a pager. Each closes [keepOpen] after the last page asked of any, or with the
 *   session ([close]). An open document costs a file descriptor and its parsed structure, never its
 *   bytes. With [keepOpen] zero it closes as soon as no page of it is wanted: for a platform where an
 *   open file is in the way of other programs.
 */
internal class ViewedDocuments(
    private val scope: CoroutineScope,
    private val fs: LibraryFileSystem,
    private val pdfEngine: PdfEngine,
    private val renderGate: RenderGate,
    private val keepOpen: Duration,
    /** Told that a document's file holds other bytes, for the rescan that sorts out what it is now. */
    private val onStaleFile: () -> Unit,
) {
    /** An open document, and the stat its file had when it was proven the document's. */
    private class View(
        val proof: FileMeta,
        private val file: OpenFile,
        val pdf: PdfDocumentHandle,
    ) {
        fun close() = file.use { pdf.close() }

        suspend fun holds(docId: String): Boolean =
            runCatchingCancellable { file.sha256() == docId }.getOrDefault(false)
    }

    private class Slot {
        /** Held for each page drawn, and whenever [view] is read or replaced. */
        val turn = Mutex()
        var view: View? = null

        /** How many pages are drawn or waiting; guarded by [slots]' lock. Only an unused slot goes. */
        var users = 0

        fun closeView() {
            view?.also { view = null }?.close()
        }
    }

    /** By document id, the one viewed longest ago first; guarded by [lock]. */
    private val slots = LinkedHashMap<String, Slot>()
    private val lock = Mutex()
    private var closing: Job? = null

    /**
     * Page [pageIndex] of [row]'s document as a PNG, or null when it has no such page or its file is
     * not there as the document's. Throws when the file cannot be read or drawn.
     */
    suspend fun renderPage(
        row: DocumentEntity,
        pageIndex: Int,
        maxDim: Int,
    ): ByteArray? {
        val slot =
            lock.withLock {
                closing?.cancel()
                // Taken out and put back: the last one is the one viewed last.
                (slots.remove(row.docId) ?: Slot()).also {
                    it.users++
                    slots[row.docId] = it
                }
            }
        try {
            return slot.turn.withLock { renderGate.render { slot.draw(row, pageIndex, maxDim) } }
        } finally {
            withContext(NonCancellable) { release(slot) }
        }
    }

    private suspend fun Slot.draw(
        row: DocumentEntity,
        pageIndex: Int,
        maxDim: Int,
    ): ByteArray? {
        val current = view?.takeIf { fs.stat(row.relPath) == it.proof } ?: reopen(row) ?: return null
        // A page given up on (turned past) is drawn to its end first, so the document stays sound.
        val drawn = runCatchingCancellable { current.pdf.renderPagePngOrNull(pageIndex, maxDim) }
        if (fs.stat(row.relPath) != current.proof) {
            val its = current.holds(row.docId)
            closeView()
            if (!its) {
                onStaleFile()
                return null
            }
        }
        // Asked for again, the page gets a document opened afresh.
        return drawn.onFailure { closeView() }.getOrThrow()
    }

    private suspend fun Slot.reopen(row: DocumentEntity): View? {
        closeView()
        val proof = fs.heldDocumentStat(row)
        if (proof == null) {
            onStaleFile()
            return null
        }
        val file = fs.openFile(row.relPath)
        try {
            // The file opened is the one proven only while the path still shows that one.
            if (fs.stat(row.relPath) == proof) view = View(proof, file, pdfEngine.open(file))
        } finally {
            if (view == null) file.close()
        }
        return view
    }

    private suspend fun release(slot: Slot) {
        lock.withLock {
            slot.users--
            closeUnused(keep = if (keepOpen == Duration.ZERO) 0 else MAX_OPEN)
            closing?.cancel()
            if (slots.isNotEmpty()) {
                closing =
                    scope.launch {
                        delay(keepOpen)
                        lock.withLock { closeUnused(keep = 0) }
                    }
            }
        }
    }

    /** Close the documents no page is wanted of, the one viewed longest ago first, down to [keep] open. */
    private fun closeUnused(keep: Int) {
        val unused = slots.entries.filter { it.value.users == 0 }.take((slots.size - keep).coerceAtLeast(0))
        unused.forEach { (docId, slot) ->
            slots -= docId
            slot.closeView()
        }
    }

    /** Close every document, once no page is being drawn any more. */
    suspend fun close() = lock.withLock { closeUnused(keep = 0) }

    private companion object {
        const val MAX_OPEN = 3
    }
}
