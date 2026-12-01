package dev.npn.core.fs

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Runs [next] once, just before the app deletes the file at [path] or renames it away: another
 * process's write landing at that moment.
 */
internal class BeforeRemovalAt(
    private val path: String,
) {
    @Volatile var next: (suspend () -> Unit)? = null

    private suspend fun landing(relPath: String) {
        if (relPath == path) next?.also { next = null }?.invoke()
    }

    fun over(fs: LibraryFileSystem): LibraryFileSystem =
        object : LibraryFileSystem by fs {
            override suspend fun delete(relPath: String) {
                landing(relPath)
                fs.delete(relPath)
            }

            override suspend fun claimDocument(
                fromRelPath: String,
                toRelPath: String,
            ) {
                landing(fromRelPath)
                fs.claimDocument(fromRelPath, toRelPath)
            }
        }
}

/**
 * Put [bytes] at [relPath] under [libRoot] as a sync tool does: written under a temporary name,
 * renamed over the file there.
 */
internal fun replaceByRename(
    libRoot: Path,
    relPath: String,
    bytes: ByteArray,
) {
    val target = libRoot.resolve(relPath)
    val temp = target.resolveSibling(".syncthing.${target.fileName}.tmp")
    Files.write(temp, bytes)
    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}
