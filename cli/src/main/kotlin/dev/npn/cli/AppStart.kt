package dev.npn.cli

import kotlinx.coroutines.delay

/**
 * How the app takes the library when it starts, one look at a time; the app waits between looks
 * (without a window first, then with one that says a command has the library).
 *
 * It holds the start lock from its first look until it has the library or gives up, so no command
 * starts the app in the background meanwhile: above all not in the moment a handover frees the
 * library. Where another process has the library, it asks that one which it is ([askForLibrary]) on
 * every look: the app in the background hands the library over, and is waited for; another app keeps
 * it, and this one says so and quits. Whoever has the library answers from the moment it has it until
 * it lets go, so a holder nobody answers for, look after look, is an app that does not listen (its
 * command line is off, or it is a build from before the command line).
 */
class AppStart(
    paths: CliPaths = CliPaths.default(),
    private val log: (String) -> Unit,
    /** Ask whoever has the library which it is, asking the app in the background to hand it over. */
    private val askForLibrary: () -> Holder = { askForLibrary(paths) },
) : AutoCloseable {
    /** What a look found. */
    enum class Outcome {
        /** The app has the library now. */
        TAKEN,

        /** Another app has it: this one shows that and quits. */
        APP,

        /** The app in the background has it and hands it over, or a command is starting one: look again in a moment. */
        WAIT,
    }

    private val start = ProcessLock(paths.startLock)

    /** The app's hold on the library, once [look] has taken it: for as long as the app runs. */
    val lock = ProcessLock(paths.lockFile)

    private var unanswered = 0
    private var asked = false

    fun look(): Outcome {
        // Unsupported: a filesystem that cannot lock, where the instance lock is not kept either.
        if (start.claim() == ProcessLock.Claim.HELD) return Outcome.WAIT
        return when (lock.claim()) {
            ProcessLock.Claim.TAKEN -> {
                start.release()
                Outcome.TAKEN
            }

            ProcessLock.Claim.UNSUPPORTED -> {
                log("cannot lock the app's data folder: starting without the single-instance guard")
                start.release()
                Outcome.TAKEN
            }

            ProcessLock.Claim.HELD -> {
                heldBy(askForLibrary())
            }
        }
    }

    /**
     * [look] until the app has the library or another app has it, at most [looks] times,
     * [ProcessLock.LOOK] apart; [Outcome.WAIT] when it still waits after them.
     */
    suspend fun await(looks: Int = Int.MAX_VALUE): Outcome {
        repeat(looks) {
            val outcome = look()
            if (outcome != Outcome.WAIT) return outcome
            delay(ProcessLock.LOOK)
        }
        return Outcome.WAIT
    }

    private fun heldBy(holder: Holder): Outcome =
        when (holder) {
            Holder.APP -> {
                start.release()
                Outcome.APP
            }

            Holder.HEADLESS -> {
                if (!asked) log("Asked the app in the background for the library")
                asked = true
                unanswered = 0
                Outcome.WAIT
            }

            // Took the question and said nothing: a host that is ending, or an older build's; it lets
            // go in a moment, or answers.
            Holder.SILENT -> {
                Outcome.WAIT
            }

            // Held, and nobody listens: an app whose command line is off. The app in the background
            // listens a moment after it takes the lock; a few looks give it that moment.
            Holder.NONE -> {
                if (++unanswered < UNANSWERED_LOOKS) {
                    Outcome.WAIT
                } else {
                    start.release()
                    Outcome.APP
                }
            }
        }

    /** Give up waiting: commands may start the app in the background again. */
    override fun close() = start.release()

    companion object {
        /** Looks, [ProcessLock.LOOK] apart, that find the library held and nobody listening: then it is an app's. */
        const val UNANSWERED_LOOKS = 5
    }
}
