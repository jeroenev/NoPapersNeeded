package dev.npn.core.sim

import dev.npn.core.app.LibrarySessionImpl
import kotlin.random.Random

/**
 * Turn to a page of [doc], or draw its thumbnail. A page names the bytes it was drawn from
 * ([SimPdfEngine]), and is the document's or none, whatever becomes of its file meanwhile; a
 * thumbnail is checked as it is kept ([MemoryThumbnailStore]).
 */
internal fun view(
    random: Random,
    sim: Simulation,
    doc: SimDoc,
): Planned.Act {
    val pages = sim.known[doc.docId]?.let(SimPdf::pagesOf) ?: 1
    val page = random.nextInt(pages + 1) - 1
    if (page < 0) {
        return Planned.Act("draw the thumbnail of ${doc.short()}") { session ->
            if (session.content.thumbnailPath(doc.docId) == null) "none" else "drawn"
        }
    }
    return Planned.Act("view page $page of ${doc.short()}") { session ->
        val drawn = session.page(doc.docId, page)
        check(drawn == null || drawn == "png:${doc.docId}:$page") { "page $page of ${doc.docId} is $drawn" }
        if (drawn == null) "none" else "drawn"
    }
}

/** Why a document of [live], its file at rest, does not show its page, or null when it does. */
internal suspend fun pageNotShown(
    session: LibrarySessionImpl,
    live: LibraryView,
): String? {
    val docId = live.live.keys.lastOrNull() ?: return null
    val drawn = session.page(docId, 0)
    return if (drawn == "png:$docId:0") null else "page 0 of ${docId.take(ID)}, at rest, is $drawn"
}

private suspend fun LibrarySessionImpl.page(
    docId: String,
    page: Int,
): String? = content.renderPage(docId, page, PAGE_PIXELS)?.decodeToString()

private const val PAGE_PIXELS = 1000
private const val ID = 10
