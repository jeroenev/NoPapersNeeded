package dev.npn.core.sim

import dev.npn.core.fs.NpnPaths
import kotlinx.coroutines.currentCoroutineContext

/**
 * After a full sync every replica's keep gate ([dev.npn.core.app.KeepGate]) waits only for a device
 * that published no acknowledgment record in any of [folders] (a session cut short before its
 * first, whose marker alone tells of it): every replica runs this build, which lists `keep-v1`, and
 * the sync carries every device's records. A gate held shut by a device that did write records is
 * one the sync failed to carry them to (cloud sync once uploaded none, and the gate never opened in
 * a cloud-synced library). Where the seed shares the library with a device on a build from before
 * records ([SyncConfig.olderBuild]), every gate must wait for that one: its marker
 * alone keeps the gate shut, and the run exercises a library whose trashes keep their files in
 * `.npn/trash/` throughout. Returns the replica and why, or null.
 */
internal fun keepGatesWaitingOnRecords(
    world: SimWorld,
    folders: List<InMemoryLibraryFileSystem>,
    replicas: List<Pair<String, SimReplica>>,
    sync: SyncConfig,
): Pair<String, String>? {
    val olderBuild = SyncConfig.OLDER_BUILD_DEVICE.takeIf { sync.olderBuild }
    val recorded =
        folders.flatMapTo(HashSet()) { fs ->
            fs
                .allFiles()
                .keys
                .filter { it.startsWith("${NpnPaths.ACKS_DIR}/") }
                .map { it.split('/')[2] }
        }
    return replicas.firstNotNullOfOrNull { (name, replica) ->
        val session = replica.session ?: return@firstNotNullOfOrNull null
        world.read("$name's keep gate") { session.keepGate.refresh() }
        val waiting = session.keepGate.waiting.value
        if (olderBuild != null && olderBuild !in waiting) {
            return@firstNotNullOfOrNull name to
                "$name's keep gate does not wait after a full sync for the older build whose marker " +
                "is in the folder (${olderBuild.take(ID_CHARS)}): it waits for ${waiting.sorted()}"
        }
        waiting
            .intersect(recorded)
            .takeIf { it.isNotEmpty() }
            ?.let { held ->
                name to
                    "$name's keep gate still waits after a full sync for devices that published " +
                    "acknowledgment records: ${held.sorted().joinToString { it.take(ID_CHARS) }}"
            }
    }
}

/**
 * Whether the keep gate was shut as the app decided on the original of a bake of [docId], seen from the
 * calls it makes in the folder. The bake decides whether to keep the original between two calls of its own: the last
 * one of its relink's rescan, and its look at the file under the recovery name to delete it. Only a
 * gate shut all the way from the one to the other was surely shut as the bake decided, and leaving the
 * original out of the keep store was then right: a new device's marker shuts it until that device's
 * record arrives (seed 77000011). A gate that changed in between proves nothing and excuses nothing,
 * so no loss passes unseen; a bake that decided in such a moment is reported, though it may be right.
 * Nor does one that shut once the bake was at work in the keep store: it goes there for its original
 * only when it found the gate open.
 * No change passes unseen either, as the gate reads the devices' folders each time before it changes.
 */
internal class KeepGateAtBake(
    private val docId: String,
    private val gateOpen: () -> Boolean,
) {
    /** Whether the gate was shut at every call since the last one of each strand, that one included. */
    private val shutSinceCallOf = HashMap<SimStrand?, Boolean>()

    /** The strands that called at the keep store's place for the original. */
    private val keeping = HashSet<SimStrand?>()

    /** Whether it was from the call before a strand's last look at each recovery name until that look. */
    private val atLook = HashMap<Pair<SimStrand?, String>, Boolean>()

    /** What [atLook] said of each recovery name on the strand that asked for its delete. */
    private val atDelete = HashMap<String, Boolean>()

    /** The app asks for [method] at [path], on the [SimStrand] this runs in ([InMemoryLibraryFileSystem.onAsked]). */
    suspend fun asked(
        method: FsMethod,
        path: String,
    ) {
        val strand = currentCoroutineContext()[SimStrand]
        val shut = !gateOpen()
        if (!shut) shutSinceCallOf.replaceAll { _, _ -> false }
        val sinceLast = shutSinceCallOf.put(strand, shut) ?: false
        if (path.startsWith("${NpnPaths.Keep.dir(docId)}/")) keeping += strand
        if (!NpnPaths.Temp.isRecovery(path)) return
        if (method == FsMethod.STAT) atLook[strand to path] = sinceLast && strand !in keeping
        if (method == FsMethod.DELETE) atDelete[path] = atLook[strand to path] ?: false
    }

    /** Whether the gate was surely shut as the app decided on the original it deleted from [aside]. */
    fun shutFor(aside: String): Boolean = atDelete[aside] == true
}

/**
 * Put an older build's installation marker in each of [folders], those of the replicas there from
 * the start, as a device that opened the library once and synced left it: the sync tool (or each
 * replica's cloud sync) has it from their first scans, and a replica that joins later is sent it
 * with the rest. One mtime in every folder, as the tool carries it.
 */
internal fun plantOlderBuild(
    folders: List<InMemoryLibraryFileSystem>,
    trace: MutableList<String>,
) {
    val first = folders.first()
    first.externalWriteAtomic(SyncConfig.OLDER_BUILD_MARKER, SyncConfig.OLDER_BUILD_MARKER_BYTES)
    val mtime = first.mtimeAt(SyncConfig.OLDER_BUILD_MARKER)!!
    folders.drop(1).forEach {
        it.externalWriteAtomic(SyncConfig.OLDER_BUILD_MARKER, SyncConfig.OLDER_BUILD_MARKER_BYTES, mtime)
    }
    trace += "   an older build's installation marker is in the folder: every keep gate stays shut"
}

private const val ID_CHARS = 10
