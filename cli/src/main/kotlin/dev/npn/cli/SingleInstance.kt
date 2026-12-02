package dev.npn.cli

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * One process per user on the app's data: the running app, the app running in the background for
 * the command line ([HeadlessHost]), or a command the command line runs on its own while neither
 * is. Two would open the same index databases and drain the same queues, which assumes a single
 * process; they would also overwrite each other's settings. The first takes an exclusive lock on a
 * file in the app data directory and holds it until it exits or [release]s it; a second one finds
 * it taken, and reads from the file which kind of process holds it ([holder]).
 *
 * A process that wants the library claims it, and reads [holder] when it cannot ([LockWatch]). Only
 * a command holding the [StartLock] claims it for a moment and lets go (to see that the library is
 * free before it starts the app in the background); nothing else takes it only to look, as a look
 * that took it for a moment would make a real claim at that moment fail.
 */
object SingleInstance {
    // The app never releases it by hand; the OS drops it when the process ends, however it ends.
    private var held: FileLock? = null
    private var heldFile: Path? = null
    private var namedUntilExit = false

    /**
     * False once a [claim] ran unguarded on a filesystem that cannot lock: such a process may run
     * beside another, so it must not start more of them (the app in the background never runs so),
     * and a command never opens the library in it ([OwnHost]).
     */
    @Volatile
    var guarded: Boolean = true
        private set

    /**
     * Take the lock on [lockFile]; false when another running instance holds it. A filesystem
     * that cannot lock at all (some network home directories) does not keep the app from starting:
     * it runs unguarded, as before this lock existed, and [guarded] says so.
     */
    @Synchronized
    fun claim(
        lockFile: Path,
        holder: Holder = Holder.APP,
        log: (String) -> Unit,
    ): Boolean {
        try {
            val lock = LockFiles.tryLock(lockFile) ?: return false
            held = lock
            heldFile = lockFile
            guarded = true
            // Advisory: a lock on Linux does not keep another process from reading the file.
            LockFiles.write(lockFile, holder.name)
            clearNameOnExit()
        } catch (e: IOException) {
            log("cannot lock $lockFile, starting without the single-instance guard: ${e.message}")
            guarded = false
        }
        return true
    }

    /**
     * The holder's name goes when the process ends, however a signal ends it, not only when it
     * [release]s the lock: the app never does, and its name left in the file would be read as the
     * holder by the next process whose claim fails in the moment before the next holder writes its own.
     */
    private fun clearNameOnExit() {
        if (namedUntilExit) return
        namedUntilExit = true
        Runtime.getRuntime().addShutdownHook(
            Thread({
                synchronized(this) {
                    heldFile?.let { file ->
                        try {
                            LockFiles.write(file, "")
                        } catch (_: IOException) {
                            // The lock goes with the process anyway.
                        }
                    }
                }
            }, "npn-lock-name"),
        )
    }

    /**
     * Which kind of process holds the lock on [lockFile], as its holder wrote it. Null while the file
     * names none: a holder that took the lock a moment ago and is about to write its name, one that
     * is ending, or an app build from before holders were named, which never does. [LockWatch] looks
     * again before it takes a null for [Holder.APP].
     */
    fun holder(lockFile: Path): Holder? =
        try {
            val name = LockFiles.read(lockFile).trim()
            if (name.isEmpty()) null else Holder.entries.firstOrNull { it.name == name } ?: Holder.APP
        } catch (_: IOException) {
            Holder.APP
        }

    /** How many looks, [LOOK] apart, find no holder's name before a caller takes it for an older app's lock. */
    const val UNNAMED_LOOKS = 5

    /** How long every process that waits for a lock, or for the app to answer, waits between looks. */
    val LOOK: Duration = 200.milliseconds

    /**
     * Who holds the lock: the app, for as long as it runs; the app in the background, until it has
     * been idle a while or the app asks for the library; or a command, for as long as it takes.
     */
    enum class Holder { APP, HEADLESS, COMMAND }

    /** Whether this process holds the lock now: it has the library open, or is about to. */
    @Synchronized
    fun holding(): Boolean = held != null

    /**
     * Give the lock up before the process ends: a command that ran on its own is done with the
     * library. The holder's name goes first, so the file names nobody while nobody holds it.
     */
    @Synchronized
    fun release() {
        val lock = held ?: return
        try {
            heldFile?.let { LockFiles.write(it, "") }
            lock.release()
        } catch (_: IOException) {
            // The process is about to end, which drops the lock anyway.
        }
        held = null
        heldFile = null
    }
}

/**
 * The lock files, each opened once for the life of the process and never closed. On Linux, closing
 * any descriptor of a file drops every lock the process holds on it, whichever descriptor took it:
 * so a second channel to look at a lock this process holds, or to try one it holds already, would
 * give the lock away. Every lock is taken, and every name read and written, through the one channel.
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

    /** What [file] says, up to a holder's name's worth. */
    fun read(file: Path): String {
        val channel = channel(file)
        return synchronized(channel) {
            val buffer = ByteBuffer.allocate(NAME_BYTES)
            var more = true
            while (more && buffer.hasRemaining()) more = channel.read(buffer, buffer.position().toLong()) > 0
            String(buffer.array(), 0, buffer.position(), Charsets.UTF_8)
        }
    }

    /** Make [file] say [text] alone. */
    fun write(
        file: Path,
        text: String,
    ) {
        val channel = channel(file)
        synchronized(channel) {
            channel.truncate(0)
            channel.write(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), 0)
            channel.force(false)
        }
    }

    private const val NAME_BYTES = 64
}

/**
 * The one rule for a process that wants the library, look by look: it claims the lock as [holder],
 * or learns who has it. A holder that has not written its name yet is looked at again, and taken
 * for an app (an older build names none) only after [SingleInstance.UNNAMED_LOOKS] looks. The app,
 * the app in the background and a command all decide by this.
 */
class LockWatch(
    private val lockFile: Path,
    private val holder: SingleInstance.Holder,
    private val log: (String) -> Unit,
) {
    /** What one look found. */
    sealed interface Seen {
        /** This process has the lock now. */
        data object Claimed : Seen

        /** Another process has it, and said which kind it is. */
        data class HeldBy(
            val holder: SingleInstance.Holder,
        ) : Seen

        /** Another process has it and has not said which kind yet: look again. */
        data object Unnamed : Seen
    }

    private var unnamed = 0

    fun look(): Seen {
        if (SingleInstance.claim(lockFile, holder, log)) return Seen.Claimed
        val named = SingleInstance.holder(lockFile)
        return when {
            named != null -> Seen.HeldBy(named).also { unnamed = 0 }
            ++unnamed >= SingleInstance.UNNAMED_LOOKS -> Seen.HeldBy(SingleInstance.Holder.APP)
            else -> Seen.Unnamed
        }
    }
}

/**
 * Who may start the app in the background now. A command holds it from deciding to start one until
 * that process holds the library; the app holds it from its start until it has the library. So a
 * command never starts one while another command is starting one, or while the app waits for the
 * library (a handover above all, where the library is free for a moment), and the app never starts
 * while a command is starting one. Its file is beside the instance lock.
 *
 * Not a singleton, unlike [SingleInstance]: each holder is its own, so a test can run several in
 * one process, where a lock another holder in this process has reads as busy.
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
            val taken = LockFiles.tryLock(file) ?: return Take.BUSY
            lock = taken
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
