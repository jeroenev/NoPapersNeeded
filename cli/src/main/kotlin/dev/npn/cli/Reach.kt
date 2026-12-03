package dev.npn.cli

import dev.npn.core.util.NpnLog
import dev.npn.core.util.warn
import kotlinx.coroutines.delay
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// How a command reaches the process that runs it: the open app or the app in the background over the
// socket, or, where neither will, the command's own process. One rule ([ReachRule]) decides from
// what each look found ([HostLook]), and one loop ([reachHost]) looks, asks the socket and does what
// the rule says. docs/CLI_MODE.md, "The locks", is the same rule as a table.

/** What one look for a host found, past a socket that did not run the command. */
internal enum class HostLook {
    /**
     * A host took the connection and closed it before it started the command: it runs as many as
     * it runs at once, or hands the library over.
     */
    HOST_BUSY,

    /** Nobody listens, and the command needs no library, so it did not look further. */
    NO_HOST,

    /** The app in the background this command started still runs: it is opening the library. */
    STARTED_RUNNING,

    /** The filesystem cannot lock: nothing here can be kept to one process. */
    UNSUPPORTED,

    /** Another command starts the app in the background, or the app takes the library ([StartLock]). */
    STARTING,

    /** Nobody has the library. */
    FREE,

    /** The open app has the library, and does not answer (yet). */
    APP,

    /** The app in the background has the library, and does not listen yet. */
    HEADLESS,

    /** A command that opened the library itself has it. */
    COMMAND,

    /** A process has the library and has not said which kind it is yet. */
    UNNAMED,
}

/** What a command does after a look, as [ReachRule] decides it. */
internal sealed interface Step {
    /** Look again in [SingleInstance.LOOK]. */
    data object Wait : Step

    /** Start the app in the background, then look again. */
    data object Launch : Step

    /** Run the command in this process ([OwnHost]), which waits for the library or says why it cannot. */
    data object RunHere : Step

    /** Stop waiting: [message] on stderr, and [exit]. */
    data class GiveUp(
        val exit: Exit,
        val message: String,
    ) : Step
}

/**
 * The command's side of the locks, look by look: whether it waits, starts the app in the background,
 * runs itself or gives up. It keeps its own count of looks, so it knows no clock.
 *
 * [canLaunch]: this install can start the app in the background, and the command needs the library.
 */
internal class ReachRule(
    private val canLaunch: Boolean,
    /** How long a command waits for a host in all. */
    private val patience: Duration = REACH_WAIT,
) {
    /** Whether this command started the app in the background. */
    var launched = false
        private set

    private var appLooks = 0
    private var waited = Duration.ZERO

    fun next(found: HostLook): Step {
        val step = decide(found)
        if (step != Step.Wait) return step
        if (waited >= patience) return giveUp(found)
        waited += SingleInstance.LOOK
        return step
    }

    private fun decide(found: HostLook): Step =
        when (found) {
            // It answers once a command it runs is done, or the app it hands over to does.
            HostLook.HOST_BUSY -> Step.Wait

            HostLook.NO_HOST, HostLook.UNSUPPORTED -> Step.RunHere

            // It is done soon; the command's own process waits for it, and says when it does not end.
            HostLook.COMMAND -> Step.RunHere

            HostLook.STARTED_RUNNING, HostLook.STARTING, HostLook.HEADLESS, HostLook.UNNAMED -> Step.Wait

            // Free again after this command started one: it ended before it answered.
            HostLook.FREE -> if (canLaunch && !launched) Step.Launch.also { launched = true } else Step.RunHere

            // An app that has just started listens in a moment; one that does not is for the command's
            // own process to report (exit 9).
            HostLook.APP -> if (++appLooks < APP_LOOKS) Step.Wait else Step.RunHere
        }

    private fun giveUp(found: HostLook): Step =
        if (found == HostLook.HOST_BUSY) {
            Step.GiveUp(Exit.BUSY, "The app did not take the command in time. Run it again in a moment.")
        } else {
            Step.GiveUp(Exit.FAILED, "The app did not answer in time. Run the command again in a moment.")
        }

    companion object {
        /** How long a command waits for a host: the app in the background to start and open, or a handover. */
        val REACH_WAIT = 3.minutes

        /** Looks, [SingleInstance.LOOK] apart, at an app that holds the library and does not answer: 10 s. */
        val APP_LOOKS = (10.seconds / SingleInstance.LOOK).toInt()
    }
}

/**
 * What a command finds when it looks at the locks, and what it holds meanwhile. It looks at the
 * library only while it holds the [StartLock], and holds that lock from finding the library free,
 * through starting the app in the background, until that process holds the library: so no two
 * commands start one, and none starts one while the app takes the library over.
 */
private class Looks(
    private val paths: CliPaths,
    private val needsLibrary: Boolean,
    private val log: NpnLog,
) : AutoCloseable {
    private val start = StartLock(paths.startLock)
    private val watch = LockWatch(paths.lockFile, SingleInstance.Holder.COMMAND) { log.warn(it) }
    private var running: (() -> Boolean)? = null

    fun look(answer: Answer): HostLook {
        if (answer == Answer.Later) return HostLook.HOST_BUSY
        if (!needsLibrary) return HostLook.NO_HOST
        running?.let { alive ->
            if (alive()) {
                // It holds the library: another command, or the app, may look at it now.
                if (start.held && SingleInstance.holder(paths.lockFile) == SingleInstance.Holder.HEADLESS) {
                    start.release()
                }
                return HostLook.STARTED_RUNNING
            }
            // Ended: it quit for the app, which then has the library, or it could not start.
            running = null
            start.release()
        }
        return when (start.take()) {
            StartLock.Take.UNSUPPORTED -> HostLook.UNSUPPORTED
            StartLock.Take.BUSY -> HostLook.STARTING
            StartLock.Take.TAKEN -> library()
        }
    }

    private fun library(): HostLook =
        when (val seen = watch.look()) {
            // Held on to: a launch follows, or the command runs itself, which lets go of it first.
            LockWatch.Seen.Claimed -> {
                SingleInstance.release()
                HostLook.FREE
            }

            is LockWatch.Seen.HeldBy -> {
                start.release()
                when (seen.holder) {
                    SingleInstance.Holder.APP -> HostLook.APP
                    SingleInstance.Holder.HEADLESS -> HostLook.HEADLESS
                    SingleInstance.Holder.COMMAND -> HostLook.COMMAND
                }
            }

            LockWatch.Seen.Unnamed -> {
                start.release()
                HostLook.UNNAMED
            }
        }

    /** Start it, holding on to the start lock until it holds the library; false where it cannot start. */
    fun launch(launcher: HeadlessLauncher): Boolean =
        try {
            running = launcher.launch()
            true
        } catch (e: IOException) {
            log.warn("Command line: the app did not start in the background", e)
            false
        }

    override fun close() = start.release()
}

/**
 * Run [argv] on the app that listens, the open one or the one in the background, which this starts
 * when none runs and [launcher] can. Null where the command's own process runs it ([ReachRule]).
 */
internal suspend fun reachHost(
    argv: List<String>,
    paths: CliPaths,
    launcher: HeadlessLauncher?,
    io: CliIo,
    log: NpnLog,
    rule: ReachRule = ReachRule(canLaunch = launcher != null && CliHost.readsLibrary(argv)),
): Int? {
    val looks = Looks(paths, CliHost.readsLibrary(argv), log)
    try {
        var waited = Duration.ZERO
        var told = false
        while (true) {
            val answer = CliClient.ask(paths.socket, argv, io, log)
            if (answer is Answer.Ran) return answer.code
            when (val step = rule.next(looks.look(answer))) {
                Step.Wait -> {
                    if (!told && waited >= NOTICE_AFTER && !CliHost.wantsJson(argv)) {
                        io.err.println(waitingNotice(rule.launched))
                        told = true
                    }
                    delay(SingleInstance.LOOK)
                    waited += SingleInstance.LOOK
                }

                Step.Launch -> {
                    if (launcher == null || !looks.launch(launcher)) return null
                }

                Step.RunHere -> {
                    if (rule.launched) log.warn("Command line: the app in the background ended before it answered")
                    return null
                }

                is Step.GiveUp -> {
                    io.err.println(step.message)
                    return step.exit.code
                }
            }
        }
    } finally {
        looks.close()
    }
}

private fun waitingNotice(launched: Boolean) =
    if (launched) "Starting the app in the background..." else "Waiting for the app..."

/** When a command that waits for the app, or for the library in it, says so. */
internal val NOTICE_AFTER = 1.5.seconds
