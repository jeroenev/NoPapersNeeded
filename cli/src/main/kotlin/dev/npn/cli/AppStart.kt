package dev.npn.cli

/**
 * How the app takes the library when it starts, one look at a time; the app waits between looks
 * (without a window first, then with one that says a command has the library).
 *
 * It holds the [StartLock] from its first look until it has the library or gives up, so no command
 * starts the app in the background meanwhile: above all not in the moment a handover frees the
 * library. The app in the background is asked to hand the library over on every look, as it may be
 * opening the library with nobody listening yet; a command of its own is waited for.
 */
class AppStart(
    paths: CliPaths = CliPaths.default(),
    private val log: (String) -> Unit,
    /** Ask the app in the background for the library; whether one listened. */
    private val askForLibrary: () -> Boolean = { askBackgroundForLibrary(paths) },
) : AutoCloseable {
    /** What a look found. */
    enum class Outcome {
        /** The app has the library now. */
        TAKEN,

        /** Another app has it: this one shows that and quits. */
        APP,

        /** A command has it, or is starting the app in the background: look again in a moment. */
        WAIT,
    }

    private val start = StartLock(paths.startLock)
    private val watch = LockWatch(paths.lockFile, SingleInstance.Holder.APP, log)

    fun look(): Outcome {
        // Unsupported: a filesystem that cannot lock, where the instance lock is not kept either.
        if (start.take() == StartLock.Take.BUSY) return Outcome.WAIT
        return when (val seen = watch.look()) {
            LockWatch.Seen.Claimed -> {
                start.release()
                Outcome.TAKEN
            }

            is LockWatch.Seen.HeldBy -> {
                heldBy(seen.holder)
            }

            LockWatch.Seen.Unnamed -> {
                Outcome.WAIT
            }
        }
    }

    private fun heldBy(holder: SingleInstance.Holder): Outcome =
        when (holder) {
            SingleInstance.Holder.APP -> {
                start.release()
                Outcome.APP
            }

            SingleInstance.Holder.HEADLESS -> {
                if (askForLibrary()) log("Asked the app in the background for the library")
                Outcome.WAIT
            }

            SingleInstance.Holder.COMMAND -> {
                Outcome.WAIT
            }
        }

    /** Give up waiting: commands may start the app in the background again. */
    override fun close() = start.release()
}
