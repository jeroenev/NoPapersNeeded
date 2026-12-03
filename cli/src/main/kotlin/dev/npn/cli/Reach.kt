package dev.npn.cli

import dev.npn.core.util.NpnLog
import dev.npn.core.util.reason
import dev.npn.core.util.warn
import kotlinx.coroutines.delay
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// How a command that needs the library reaches the process that runs it: the open app or the app
// in the background, over the socket. Where neither listens, it starts the app in the background.
// One rule ([ReachRule]) decides from what each look found ([HostLook]), and one loop ([reachHost])
// looks, asks the socket and does what the rule says. docs/CLI_MODE.md, "The locks", is the same
// rule as a table.

/** What one look for a host found, past a socket that did not run the command. */
internal enum class HostLook {
    /**
     * A host took the connection and closed it before it started the command: it runs as many as
     * it runs at once, or hands the library over.
     */
    HOST_BUSY,

    /** The app in the background this command started still runs: it is about to listen. */
    STARTED_RUNNING,

    /** The filesystem cannot lock: nothing here can be kept to one process. */
    UNSUPPORTED,

    /** Another command starts the app in the background, or the app takes the library ([StartLock]). */
    STARTING,

    /** Nobody has the library. */
    FREE,

    /**
     * A process has the library, and nobody listens: an app whose command line is off, or of a build
     * from before it, or the app in the background in the moment before it listens.
     */
    HELD,
}

/** What a command does after a look, as [ReachRule] decides it. */
internal sealed interface Step {
    /** Look again in [InstanceLock.LOOK]. */
    data object Wait : Step

    /** Start the app in the background, then look again. */
    data object Launch : Step

    /** Stop: [message] on stderr, and [exit]. */
    data class GiveUp(
        val exit: Exit,
        val message: String,
    ) : Step
}

/**
 * The command's side of the locks, look by look: whether it waits, starts the app in the background
 * or gives up. It keeps its own count of looks, so it knows no clock.
 *
 * [canLaunch]: this install can start the app in the background.
 */
internal class ReachRule(
    private val canLaunch: Boolean,
    /** How long a command waits for a host in all. */
    private val patience: Duration = REACH_WAIT,
) {
    /** Whether this command started the app in the background. */
    var launched = false
        private set

    private var heldLooks = 0
    private var waited = Duration.ZERO

    fun next(found: HostLook): Step {
        val step = decide(found)
        if (step != Step.Wait) return step
        if (waited >= patience) return giveUp(found)
        waited += InstanceLock.LOOK
        return step
    }

    private fun decide(found: HostLook): Step =
        when (found) {
            // It answers once a command it runs is done, or the app it hands over to does.
            HostLook.HOST_BUSY, HostLook.STARTED_RUNNING, HostLook.STARTING -> {
                Step.Wait
            }

            HostLook.UNSUPPORTED -> {
                Step.GiveUp(Exit.FAILED, UNGUARDED_MESSAGE)
            }

            HostLook.FREE -> {
                when {
                    !canLaunch -> Step.GiveUp(Exit.FAILED, NO_LAUNCHER_MESSAGE)

                    // Free again after this command started one: it ended before it answered.
                    launched -> Step.GiveUp(Exit.FAILED, ENDED_MESSAGE)

                    else -> Step.Launch.also { launched = true }
                }
            }

            // An app that has just started listens in a moment; one that does not has its command
            // line off.
            HostLook.HELD -> {
                if (++heldLooks < HELD_LOOKS) Step.Wait else Step.GiveUp(Exit.APP_RUNNING, APP_RUNNING_MESSAGE)
            }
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

        /** Looks, [InstanceLock.LOOK] apart, at a library held by a process nobody answers for: 10 s. */
        val HELD_LOOKS = (10.seconds / InstanceLock.LOOK).toInt()

        const val APP_RUNNING_MESSAGE =
            "No Papers Needed is open and has the library, and its command line is off. Turn it on in the " +
                "app (Settings > Security > Command line), or close the app, then run the command again."

        const val UNGUARDED_MESSAGE =
            "The app's data folder is on a filesystem that cannot lock files, where nothing keeps two " +
                "processes off the library at once. Open the app: commands then run through it."

        const val NO_LAUNCHER_MESSAGE =
            "This build cannot start the app in the background. Open the app, then run the command again."

        const val ENDED_MESSAGE =
            "The app in the background ended before it answered. Its log, npn.log in the app's data " +
                "folder, says why."
    }
}

/**
 * What a command finds when it looks at the locks, and what it holds meanwhile. It looks at the
 * library only while it holds the [StartLock], and holds that lock from finding the library free,
 * through starting the app in the background, until that process answers on the socket or ends: so
 * no two commands start one, and none starts one while the app takes the library over.
 */
private class Looks(
    paths: CliPaths,
) : AutoCloseable {
    private val start = StartLock(paths.startLock)
    private val instance = InstanceLock(paths.lockFile)
    private var running: (() -> Boolean)? = null

    fun look(answer: Answer): HostLook {
        if (answer == Answer.Later) return HostLook.HOST_BUSY
        running?.let { alive ->
            if (alive()) return HostLook.STARTED_RUNNING
            // Ended without answering: it could not start, or the library did not open.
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
        when (instance.claim()) {
            // Let go at once: the start lock, still held, keeps it free for the process a launch starts.
            InstanceLock.Claim.TAKEN -> {
                instance.release()
                HostLook.FREE
            }

            InstanceLock.Claim.HELD -> {
                start.release()
                HostLook.HELD
            }

            InstanceLock.Claim.UNSUPPORTED -> {
                start.release()
                HostLook.UNSUPPORTED
            }
        }

    /**
     * A host took a connection: it has the library. The one this command started answers, so the
     * start lock is nobody's again, and the app that starts now asks it for the library.
     */
    fun answered() = start.release()

    /** Start it, holding on to the start lock until it answers; why not where it cannot start. */
    fun launch(launcher: HeadlessLauncher): String? =
        try {
            running = launcher.launch()
            null
        } catch (e: IOException) {
            "The app could not be started in the background: ${e.reason()}"
        }

    override fun close() = start.release()
}

/**
 * Run [argv], a command that needs the library, on the app that listens, the open one or the one in
 * the background, which this starts when none runs and [launcher] can. The exit code.
 */
internal suspend fun reachHost(
    argv: List<String>,
    paths: CliPaths,
    launcher: HeadlessLauncher?,
    io: CliIo,
    log: NpnLog,
    rule: ReachRule = ReachRule(canLaunch = launcher != null),
): Int {
    val looks = Looks(paths)
    try {
        var waited = Duration.ZERO
        var told = false
        while (true) {
            val answer = CliClient.ask(paths.socket, argv, io, log, onConnected = looks::answered)
            if (answer is Answer.Ran) return answer.code
            when (val step = rule.next(looks.look(answer))) {
                Step.Wait -> {
                    if (!told && waited >= NOTICE_AFTER && !CliHost.wantsJson(argv)) {
                        io.err.println(waitingNotice(rule.launched))
                        told = true
                    }
                    delay(InstanceLock.LOOK)
                    waited += InstanceLock.LOOK
                }

                Step.Launch -> {
                    val why = launcher?.let(looks::launch) ?: continue
                    log.warn("Command line: the app did not start in the background")
                    return CliHost.fail(io, CliHost.wantsJson(argv), Exit.FAILED, why)
                }

                is Step.GiveUp -> {
                    if (rule.launched) log.warn("Command line: gave up on the app in the background")
                    return CliHost.fail(io, CliHost.wantsJson(argv), step.exit, step.message)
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
