package dev.npn.cli

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * One process per user on the app's data: the running app, or a command the command line runs on
 * its own while no app is. Two would open the same index databases and drain the same queues, which
 * assumes a single process; they would also overwrite each other's settings. The first takes an
 * exclusive lock on a file in the app data directory and holds it until it exits or [release]s it;
 * a second one finds it taken, and reads from the file which kind of process holds it ([holder]).
 */
object SingleInstance {
    // Kept reachable while held: a collected channel closes and drops the lock. The app never
    // releases it by hand; the OS drops it when the process ends, however it ends.
    private var held: FileLock? = null

    /**
     * Take the lock on [lockFile]; false when another running instance holds it. A filesystem
     * that cannot lock at all (some network home directories) does not keep the app from starting:
     * it runs unguarded, as before this lock existed.
     */
    @Synchronized
    fun claim(
        lockFile: Path,
        holder: Holder = Holder.APP,
        log: (String) -> Unit,
    ): Boolean =
        try {
            Files.createDirectories(lockFile.parent)
            val channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock =
                try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    // This very process holds it already, on another channel.
                    null
                }
            if (lock == null) {
                channel.close()
            } else {
                held = lock
                // Advisory: a lock on Linux does not keep another process from reading the file.
                channel.truncate(0)
                channel.write(ByteBuffer.wrap(holder.name.toByteArray()), 0)
                channel.force(false)
            }
            lock != null
        } catch (e: IOException) {
            log("cannot lock $lockFile, starting without the single-instance guard: ${e.message}")
            true
        }

    /**
     * Which kind of process holds the lock on [lockFile], as its holder wrote it. A file an older app
     * build locked holds nothing, and reads as [Holder.APP].
     */
    fun holder(lockFile: Path): Holder =
        try {
            Holder.entries.firstOrNull { it.name == Files.readString(lockFile).trim() } ?: Holder.APP
        } catch (_: IOException) {
            Holder.APP
        }

    /** Who holds the lock: the app, for as long as it runs, or a command, for as long as it takes. */
    enum class Holder { APP, COMMAND }

    /** Give the lock up before the process ends: a command that ran on its own is done with the library. */
    @Synchronized
    fun release() {
        held?.let { lock ->
            try {
                lock.release()
                lock.channel().close()
            } catch (_: IOException) {
                // The process is about to end, which drops the lock anyway.
            }
        }
        held = null
    }
}
