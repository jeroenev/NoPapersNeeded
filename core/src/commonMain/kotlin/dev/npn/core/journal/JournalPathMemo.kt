package dev.npn.core.journal

import kotlin.concurrent.Volatile

/**
 * What [JournalPaths] says of one path under the journal directory: the object store it is in
 * ([JournalPaths.objectStoreVersion]) and what file it is ([JournalPaths.classify]).
 */
internal data class JournalPathInfo(
    val storeVersion: Int?,
    val path: JournalPath,
) {
    companion object {
        fun of(relPath: String): JournalPathInfo =
            JournalPathInfo(JournalPaths.objectStoreVersion(relPath), JournalPaths.classify(relPath))
    }
}

/**
 * [JournalPathInfo] for each path of a journal listing, each path worked out once and kept for the
 * next listing while it still holds the path. A reconcile pass lists every journal object and asks
 * about each several times, and the next pass lists the same write-once objects again; working each
 * out anew (path splits and regular expressions) was most of a reconcile's time on a large journal.
 * The answer is a pure function of the path, so a kept one is the one [JournalPathInfo.of] would give;
 * keeping only the latest listing's paths bounds the memo by the journal, however many staging and
 * sync-temp names come and go.
 */
internal class JournalPathMemo {
    @Volatile
    private var known: Map<String, JournalPathInfo> = emptyMap()

    /** The info of each of [relPaths], from the last listing when it held the path. */
    fun forListing(relPaths: Collection<String>): Map<String, JournalPathInfo> {
        val previous = known
        val next = HashMap<String, JournalPathInfo>(relPaths.size * 2)
        for (relPath in relPaths) {
            next[relPath] = previous[relPath] ?: JournalPathInfo.of(relPath)
        }
        known = next
        return next
    }
}
