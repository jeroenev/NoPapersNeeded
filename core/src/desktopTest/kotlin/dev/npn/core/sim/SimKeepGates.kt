package dev.npn.core.sim

import dev.npn.core.fs.DocumentCustody
import dev.npn.core.fs.NpnPaths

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
 * Whether the keep gate was shut as the app decided on the original of a bake of [docId]: leaving it
 * out of the keep store was then right. The app says so in its log at the moment it decides
 * ([DocumentCustody.unkept]), and the gate is read right then, not taken from the app's word. When the
 * gate was shut before or after proves nothing, as it changes during a bake: a new device's marker
 * shuts it until that device's record arrives (seed 77000011), and it is shut from a session's open
 * until its first read (seeds 6245080 and 6245098). An original left out with the gate open, or
 * without a word, is a finding.
 */
internal class KeepGateAtBake(
    private val docId: String,
    private val gateOpen: () -> Boolean,
) {
    /** Whether the app decided to leave the original out, and the gate was shut as it did. */
    var wasShut = false
        private set

    /** The app logs [message] ([SimReplica.onLogged]). */
    fun logged(message: String) {
        if (message == DocumentCustody.unkept(docId)) wasShut = !gateOpen()
    }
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
