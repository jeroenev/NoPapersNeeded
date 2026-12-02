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
 * One process per user on the app's data: the running app, the app running in the background for
 * the command line ([HeadlessHost]), or a command the command line runs on its own while neither
 * is. Two would open the same index databases and drain the same queues, which assumes a single
 * process; they would also overwrite each other's settings. The first takes an exclusive lock on a
 * file in the app data directory and holds it until it exits or [release]s it; a second one finds
 * it taken, and reads from the file which kind of process holds it ([holder]).
 */
object SingleInstance {
    // Kept reachable while held: a collected channel closes and drops the lock. The app never
    // releases it by hand; the OS drops it when the process ends, however it ends.
    private var held: FileLock? = null
    private var heldFile: Path? = null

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
        // Held already by another part of this process (a test runs hosts side by side): a second
        // channel's close would drop the lock.
        if (held != null && heldFile == lockFile) {
            false
        } else {
            lock(lockFile, holder, log)
        }

    private fun lock(
        lockFile: Path,
        holder: Holder,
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
                heldFile = lockFile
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
     * Which kind of process holds the lock on [lockFile], as its holder wrote it. Null while the file
     * names none: a holder that took the lock a moment ago and is about to write its name, or an app
     * build from before holders were named, which never does. A caller looks again before it takes
     * a null for [Holder.APP] ([UNNAMED_LOOKS]).
     */
    fun holder(lockFile: Path): Holder? =
        try {
            val name = Files.readString(lockFile).trim()
            if (name.isEmpty()) null else Holder.entries.firstOrNull { it.name == name } ?: Holder.APP
        } catch (_: IOException) {
            Holder.APP
        }

    /** How many looks, [LOOK_MILLIS] apart, find no holder's name before a caller takes it for an older app's lock. */
    const val UNNAMED_LOOKS = 5
    const val LOOK_MILLIS = 200L

    /**
     * Who holds the lock: the app, for as long as it runs; the app in the background, until it has
     * been idle a while or the app asks for the library; or a command, for as long as it takes.
     */
    enum class Holder { APP, HEADLESS, COMMAND }

    /**
     * Whether a process holds the lock on [lockFile] now, this one included. It takes the lock for a
     * moment to tell, so a process that looks at the same moment may find it held, and looks again.
     * A file that cannot be locked at all counts as free, as [claim] then runs unguarded.
     */
    @Synchronized
    fun isHeld(lockFile: Path): Boolean =
        // Never another channel on a file this process has locked: closing it would drop the lock.
        if (held != null && heldFile == lockFile) {
            true
        } else {
            probe(lockFile)
        }

    private fun probe(lockFile: Path): Boolean =
        try {
            FileChannel.open(lockFile, StandardOpenOption.WRITE).use { channel ->
                val lock =
                    try {
                        channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        return true
                    }
                lock?.release()
                lock == null
            }
        } catch (_: IOException) {
            // No lock file yet, or one that cannot be locked.
            false
        }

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
        heldFile = null
    }
}
