package dev.npn.cli

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

// The two locks the app and the command line keep to, both `fcntl` locks in the app data folder that
// the OS drops with the process. `instance.lock` ([InstanceLock]) is who has the library: the app or
// the app in the background, for as long as it runs. It says nothing about its holder: the holder
// listens on the socket, which says which it is (docs/CLI_MODE.md, "The locks"). `start.lock`
// ([StartLock]) is who may take the library, or start a process that takes it, now.

/**
 * The lock files, each opened once for the life of the process and never closed. On Linux, closing
 * any descriptor of a file drops every lock the process holds on it, whichever descriptor took it:
 * so a second channel to try a lock this process holds would give the lock away. Every lock is
 * taken through the one channel.
 */
internal object LockFiles {
    private val channels = HashMap<Path, FileChannel>()

    @Synchronized
    private fun channel(file: Path): FileChannel {
        val key = file.toAbsolutePath().normalize()
        channels[key]?.takeIf { it.isOpen }?.let { return it }
        Files.createDirectories(key.parent)
        return FileChannel
            .open(key, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
            .also { channels[key] = it }
    }

    /**
     * A lock on [file]: null when another process holds it, or another holder in this one. Throws
     * [IOException] where the filesystem cannot lock.
     */
    fun tryLock(file: Path): FileLock? =
        try {
            channel(file).tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        }
}

/**
 * One process per user on the app's data: the running app, or the app running in the background
 * for the command line ([HeadlessHost]). Two would open the same index databases and drain the same
 * queues, which assume a single process; they would also overwrite each other's settings. The first
 * takes an exclusive lock on a file in the app data directory and holds it until it exits or
 * [release]s it.
 *
 * Only a process holding the [StartLock] claims it: the app, the app in the background (which a
 * command holding the start lock started), and a command that holds the start lock and claims it for
 * a moment to see that the library is free. So a look never takes it from under a real claim.
 *
 * Not a singleton: each holder is its own, so a test can run several in one process, where a lock
 * another holder in this process has reads as held.
 */
class InstanceLock(
    private val file: Path,
) {
    enum class Claim {
        /** This holder has it now. */
        TAKEN,

        /** Another holder has it. */
        HELD,

        /**
         * The filesystem cannot lock (some network home directories): nothing here can be kept to
         * one process. The app runs all the same, as before this lock existed; nothing else does.
         */
        UNSUPPORTED,
    }

    // The app never releases it by hand; the OS drops it when the process ends, however it ends.
    private var lock: FileLock? = null

    @get:Synchronized
    val held: Boolean get() = lock != null

    @Synchronized
    fun claim(): Claim {
        if (lock != null) return Claim.TAKEN
        return try {
            lock = LockFiles.tryLock(file) ?: return Claim.HELD
            Claim.TAKEN
        } catch (_: IOException) {
            Claim.UNSUPPORTED
        }
    }

    /** Give the lock up before the process ends. */
    @Synchronized
    fun release() {
        try {
            lock?.release()
        } catch (_: IOException) {
            // Dropped with the process anyway.
        }
        lock = null
    }

    companion object {
        /** How long every process that waits for a lock, or for the app to answer, waits between looks. */
        val LOOK: Duration = 200.milliseconds
    }
}

/**
 * Who may take the library, or start a process that takes it, now. A command holds it from finding
 * the library free until the app in the background it started answers on the socket; the app holds
 * it from its start until it has the library. So a command never starts one while another command is
 * starting one, or while the app waits for the library (a handover above all, where the library is
 * free for a moment), and the app never takes the library from a process a command is starting.
 *
 * Each holder is its own, as for [InstanceLock].
 */
class StartLock(
    private val file: Path,
) : AutoCloseable {
    enum class Take {
        /** This holder has it now (or had it already). */
        TAKEN,

        /** Another holder has it. */
        BUSY,

        /** The filesystem cannot lock: nothing here can be kept to one process. */
        UNSUPPORTED,
    }

    private var lock: FileLock? = null

    @get:Synchronized
    val held: Boolean get() = lock != null

    @Synchronized
    fun take(): Take {
        if (lock != null) return Take.TAKEN
        return try {
            lock = LockFiles.tryLock(file) ?: return Take.BUSY
            Take.TAKEN
        } catch (_: IOException) {
            Take.UNSUPPORTED
        }
    }

    @Synchronized
    fun release() {
        try {
            lock?.release()
        } catch (_: IOException) {
            // Dropped with the process anyway.
        }
        lock = null
    }

    override fun close() = release()
}
