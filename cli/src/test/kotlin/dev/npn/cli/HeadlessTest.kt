package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The app in the background: started by a command, used by the next, gone when idle or the app wants the library. */
class HeadlessTest {
    /** Starts the app in the background in this process, as a coroutine, rather than as a process of its own. */
    private class InProcess(
        private val rig: CliRig,
        private val idle: Duration = 5.minutes,
        private val beforeClose: suspend () -> Unit = {},
    ) : HeadlessLauncher,
        AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var launches = 0
        var host: Job? = null

        override fun launch(): () -> Boolean {
            launches++
            val settings = SettingsRepositoryImpl(NpnLog.None, rig.paths.settingsFile.toFile())
            val job =
                scope.launch {
                    HeadlessHost(rig.paths, settings, rig.install, NpnLog.None, idle, beforeClose = beforeClose).run()
                }
            host = job
            return { job.isActive }
        }

        /** Hand the library over, as the app does when it starts, and wait until it has quit. */
        suspend fun stop() {
            val job = host ?: return
            withTimeout(30.seconds) {
                while (job.isActive) {
                    askForLibrary(rig.paths)
                    delay(50)
                }
            }
        }

        override fun close() = scope.cancel()
    }

    private suspend fun CliRig.withBackground(
        access: CliAccess,
        idle: Duration = 5.minutes,
        beforeClose: suspend () -> Unit = {},
        block: suspend (InProcess) -> Unit,
    ) {
        allow(access)
        InProcess(this, idle, beforeClose).use { background ->
            try {
                block(background)
            } finally {
                background.stop()
            }
        }
    }

    @Test
    fun aCommandStartsTheAppInTheBackgroundAndTheNextOnesUseIt() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_WRITE) { background ->
                    val bytes = CliRig.pdf("Imported in the background")
                    val imported = rig.run("import", "--name", "bg.pdf", "-", stdin = bytes, launcher = background)
                    assertEquals(0, imported.code, imported.toString())

                    val status = rig.run("status", "--json", launcher = background)
                    assertTrue("\"host\":\"HEADLESS\"" in status.out.replace(" ", ""), status.toString())
                    assertTrue("\"documents\":1" in status.out.replace(" ", ""), status.toString())
                    val listed = rig.run("list", "--ids", launcher = background)
                    assertEquals(CliRig.sha256(bytes), listed.out.trim())

                    assertEquals(1, background.launches)
                    assertFalse(rig.libraryFree())
                }
                assertTrue(rig.libraryFree())
                assertFalse(Files.exists(rig.paths.socket))
            }
        }

    @Test
    fun itReadsTheLibraryFolderBeforeItAnswers() =
        runBlocking {
            CliRig().use { rig ->
                // A file the app has never seen, in a library whose index nobody has filled.
                val bytes = CliRig.pdf("Put there by hand")
                val file = Files.write(rig.library.resolve("by-hand.pdf"), bytes)
                // Long settled: a file written a moment ago may still be being written, and waits.
                Files.setLastModifiedTime(
                    file,
                    FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() - HOUR_MILLIS),
                )
                rig.withBackground(CliAccess.READ_ONLY) { background ->
                    val listed = rig.run("list", "--ids", launcher = background)
                    assertEquals(0, listed.code, listed.toString())
                    assertEquals(CliRig.sha256(bytes), listed.out.trim())
                }
            }
        }

    @Test
    fun commandsThatNeedNoLibraryStartNothing() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_WRITE) { background ->
                    for (args in listOf(
                        listOf("version"),
                        listOf("skill"),
                        listOf("--help"),
                        listOf("list", "--help"),
                        // A group alone runs nothing: it prints its usage.
                        listOf("tag"),
                    )) {
                        val ran = rig.run(*args.toTypedArray(), launcher = background)
                        assertTrue(ran.code == 0 || args == listOf("tag"), ran.toString())
                    }
                    assertEquals(0, background.launches)
                }
            }
        }

    @Test
    fun itQuitsWhenIdle() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_ONLY, idle = 300.milliseconds) { background ->
                    assertEquals(0, rig.run("list", launcher = background).code)
                    val host = assertNotNull(background.host)
                    withTimeout(30.seconds) { host.join() }
                    assertTrue(rig.libraryFree())
                    assertFalse(Files.exists(rig.paths.socket))

                    // The next command starts it again.
                    assertEquals(0, rig.run("list", launcher = background).code)
                    assertEquals(2, background.launches)
                }
            }
        }

    @Test
    fun theAppTakesTheLibraryOverOnceTheCommandsRunningAreDone() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_WRITE) { background ->
                    assertEquals(0, rig.run("list", launcher = background).code)
                    val host = assertNotNull(background.host)
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        channel.connect(UnixDomainSocketAddress.of(rig.paths.socket))
                        val out = DataOutputStream(Channels.newOutputStream(channel))
                        val input = DataInputStream(Channels.newInputStream(channel))
                        val import = Request(PROTOCOL, listOf("import", "--name", "late.pdf", "-"), "/").encode()
                        Frame.write(out, Frame.REQUEST, import)
                        assertEquals(Frame.ACCEPTED, Frame.read(input).first)
                        assertEquals(Frame.NEED_STDIN, Frame.read(input).first)

                        assertEquals(Holder.HEADLESS, askForLibrary(rig.paths))
                        // It takes no more commands, and finishes the one it runs, answering meanwhile.
                        assertEquals(Answer.Later, ask(rig, "list"))
                        delay(300)
                        assertTrue(host.isActive)
                        assertEquals(Holder.HEADLESS, askForLibrary(rig.paths))

                        val bytes = CliRig.pdf("Finished during the handover")
                        Frame.write(out, Frame.STDIN, bytes)
                        Frame.write(out, Frame.STDIN, ByteArray(0))
                        var exit: Int? = null
                        while (exit == null) {
                            val (type, body) = Frame.read(input)
                            if (type == Frame.EXIT) exit = DataInputStream(body.inputStream()).readInt()
                        }
                        assertEquals(0, exit)
                    }
                    withTimeout(30.seconds) { host.join() }
                    assertTrue(rig.libraryFree())
                    assertFalse(Files.exists(rig.paths.socket))
                }
            }
        }

    @Test
    fun aClientThatNeverSendsItsStdinDoesNotKeepTheAppWaiting() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_WRITE) { background ->
                    assertEquals(0, rig.run("list", launcher = background).code)
                    val host = assertNotNull(background.host)
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        channel.connect(UnixDomainSocketAddress.of(rig.paths.socket))
                        val out = DataOutputStream(Channels.newOutputStream(channel))
                        val input = DataInputStream(Channels.newInputStream(channel))
                        val import = Request(PROTOCOL, listOf("import", "--name", "never.pdf", "-"), "/").encode()
                        Frame.write(out, Frame.REQUEST, import)
                        assertEquals(Frame.ACCEPTED, Frame.read(input).first)
                        assertEquals(Frame.NEED_STDIN, Frame.read(input).first)

                        // Stdin left at a terminal: the handover waits for it only so long.
                        assertEquals(Holder.HEADLESS, askForLibrary(rig.paths))
                        withTimeout(60.seconds) { host.join() }
                        var exit: Int? = null
                        while (exit == null) {
                            val (type, body) = Frame.read(input)
                            if (type == Frame.EXIT) exit = DataInputStream(body.inputStream()).readInt()
                        }
                        assertEquals(Exit.FAILED.code, exit)
                    }
                    assertTrue(rig.libraryFree())
                }
            }
        }

    @Test
    fun withoutASocketItDoesNotHoldTheLibrary() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                // Where the socket's folder should be, a file: nothing could reach it.
                Files.createDirectories(rig.paths.socket.parent.parent)
                Files.write(rig.paths.socket.parent, ByteArray(0))
                val settings = SettingsRepositoryImpl(NpnLog.None, rig.paths.settingsFile.toFile())
                withTimeout(30.seconds) { HeadlessHost(rig.paths, settings, rig.install, NpnLog.None).run() }
                assertTrue(rig.libraryFree())
            }
        }

    @Test
    fun aCommandStartsNoneWhileTheAppTakesTheLibrary() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_ONLY) { background ->
                    // The app waiting for the library holds the start lock: a handover frees the
                    // library for a moment, which no command may take for a background process.
                    val app = ProcessLock(rig.paths.startLock)
                    assertEquals(ProcessLock.Claim.TAKEN, app.claim())
                    val listed = async(Dispatchers.IO) { rig.run("list", launcher = background) }
                    delay(1_000)
                    assertEquals(0, background.launches)
                    assertTrue(listed.isActive)

                    app.release()
                    assertEquals(0, withTimeout(60.seconds) { listed.await() }.code)
                    assertEquals(1, background.launches)
                }
            }
        }

    @Test
    fun theAppWaitsWhileACommandStartsOneAndThenTakesTheLibraryOver() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_ONLY) { background ->
                    var asked = 0
                    AppStart(rig.paths, log = {}, askForLibrary = {
                        asked++
                        askForLibrary(rig.paths)
                    }).use { app ->
                        // A command is starting the app in the background: the app waits, and
                        // takes nothing meanwhile.
                        ProcessLock(rig.paths.startLock).use { command ->
                            assertEquals(ProcessLock.Claim.TAKEN, command.claim())
                            assertEquals(AppStart.Outcome.WAIT, app.look())
                            assertTrue(rig.libraryFree())
                        }

                        assertEquals(0, rig.run("list", launcher = background).code)
                        val outcome =
                            withTimeout(60.seconds) {
                                var seen = app.look()
                                while (seen == AppStart.Outcome.WAIT) {
                                    delay(ProcessLock.LOOK)
                                    seen = app.look()
                                }
                                seen
                            }
                        assertEquals(AppStart.Outcome.TAKEN, outcome)
                        assertTrue(asked > 0)
                        assertTrue(app.lock.held)
                        app.lock.release()
                    }
                }
            }
        }

    @Test
    fun aCommandThatCannotHaveTheAppInTheBackgroundSaysWhyAndOpensNothing() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                // A build run some other way, which knows no launcher.
                val none = rig.run("list", launcher = null, direct = false)
                assertEquals(Exit.FAILED.code, none.code, none.toString())
                assertTrue(ReachRule.NO_LAUNCHER_MESSAGE in none.err, none.toString())

                val cannot = rig.run("list", "--json", launcher = { throw IOException("no such file") })
                assertEquals(Exit.FAILED.code, cannot.code, cannot.toString())
                assertTrue("could not be started in the background: no such file" in cannot.err, cannot.toString())

                // One that ends at once, before it answers.
                val ended = rig.run("list", launcher = { { false } })
                assertEquals(Exit.FAILED.code, ended.code, ended.toString())
                assertTrue(ReachRule.ENDED_MESSAGE in ended.err, ended.toString())
                assertTrue(rig.libraryFree())
            }
        }

    @Test
    fun statusWithoutALibraryNeedsNoHost() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                Files.delete(rig.library)
                val started = HeadlessLauncher { error("Nothing to start: the library folder is gone") }
                val status = rig.run("status", "--json", launcher = started)
                assertEquals(Exit.NO_LIBRARY.code, status.code, status.toString())
                assertTrue("is not there" in status.out, status.toString())
            }
        }

    @Test
    fun aLibraryThatDoesNotOpenIsSaidToTheCommandThatStartedIt() =
        runBlocking {
            CliRig().use { rig ->
                // Where the library keeps its own folder, a file: the library does not open.
                Files.write(rig.library.resolve(".npn"), ByteArray(0))
                rig.withBackground(CliAccess.READ_ONLY) { background ->
                    val listed = rig.run("list", launcher = background)
                    assertEquals(Exit.NO_LIBRARY.code, listed.code, listed.toString())
                    assertTrue("The library does not open" in listed.err, listed.toString())
                    val status = rig.run("status", "--json", launcher = background)
                    assertEquals(Exit.NO_LIBRARY.code, status.code, status.toString())
                    assertTrue("libraryError" in status.out, status.toString())
                    // It quits by itself, and lets go of the library.
                    withTimeout(30.seconds) { assertNotNull(background.host).join() }
                    assertTrue(rig.libraryFree())
                }
            }
        }

    @Test
    fun theCommandThatStartedItLetsTheStartLockGoOnceItAnswers() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_WRITE) { background ->
                    // A command that runs a while: an import whose stdin has not come yet.
                    val stdin = PipedOutputStream()
                    val input = PipedInputStream(stdin)
                    val importing =
                        async(Dispatchers.IO) {
                            val out = ByteArrayOutputStream()
                            val io = CliIo(PrintStream(out), PrintStream(ByteArrayOutputStream()), input, rig.dir)
                            runCli(
                                listOf("import", "--name", "slow.pdf", "-"),
                                rig.install,
                                rig.paths,
                                io,
                                NpnLog.None,
                                background,
                            )
                        }
                    // Listening: it has the library, and the command reaches it in a moment.
                    withTimeout(30.seconds) { while (!Files.exists(rig.paths.socket)) delay(20) }
                    // The app that starts now may take the start lock, and ask for the library at once.
                    val app = ProcessLock(rig.paths.startLock)
                    try {
                        withTimeout(5.seconds) { while (app.claim() != ProcessLock.Claim.TAKEN) delay(20) }
                    } finally {
                        app.release()
                    }
                    stdin.write(CliRig.pdf("Sent late"))
                    stdin.close()
                    assertEquals(0, withTimeout(60.seconds) { importing.await() })
                }
            }
        }

    @Test
    fun aCommandOfAnotherVersionMakesItQuitForItsOwn() =
        runBlocking {
            CliRig().use { rig ->
                rig.withBackground(CliAccess.READ_ONLY) { background ->
                    assertEquals(0, rig.run("list", launcher = background).code)
                    val host = assertNotNull(background.host)
                    // A command of a build installed since: told nothing ran, it asks again.
                    SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                        channel.connect(UnixDomainSocketAddress.of(rig.paths.socket))
                        val out = DataOutputStream(Channels.newOutputStream(channel))
                        val input = DataInputStream(Channels.newInputStream(channel))
                        Frame.write(out, Frame.REQUEST, Request(PROTOCOL + 1, listOf("list"), "/").encode())
                        assertFailsWith<EOFException> { Frame.read(input) }
                    }
                    // This one quits, for the command to start its own build's.
                    withTimeout(30.seconds) { host.join() }
                    assertTrue(rig.libraryFree())
                    assertEquals(0, rig.run("list", launcher = background).code)
                    assertEquals(2, background.launches)
                }
            }
        }

    @Test
    fun whileItClosesTheLibraryItStillSaysItHasIt() =
        runBlocking {
            CliRig().use { rig ->
                val closing = CompletableDeferred<Unit>()
                val closed = CompletableDeferred<Unit>()
                rig.withBackground(CliAccess.READ_ONLY, beforeClose = {
                    closing.complete(Unit)
                    closed.await()
                }) { background ->
                    assertEquals(0, rig.run("list", launcher = background).code)
                    val host = assertNotNull(background.host)
                    // Stopped as a signal stops it: its library closes while the lock is still held.
                    host.cancel()
                    withTimeout(30.seconds) { closing.await() }
                    AppStart(rig.paths, log = {}).use { app ->
                        repeat(AppStart.UNANSWERED_LOOKS * 2) {
                            assertEquals(AppStart.Outcome.WAIT, app.look())
                            delay(ProcessLock.LOOK)
                        }
                        closed.complete(Unit)
                        withTimeout(30.seconds) { host.join() }
                        assertEquals(AppStart.Outcome.TAKEN, app.look())
                        app.lock.release()
                    }
                }
            }
        }

    @Test
    fun itIsNotStartedWhileAnotherProcessHasTheLibrary() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                val app = ProcessLock(rig.paths.lockFile)
                assertEquals(ProcessLock.Claim.TAKEN, app.claim())
                try {
                    val settings = SettingsRepositoryImpl(NpnLog.None, rig.paths.settingsFile.toFile())
                    withTimeout(10.seconds) { HeadlessHost(rig.paths, settings, rig.install, NpnLog.None).run() }
                    assertTrue(app.held)
                    assertFalse(Files.exists(rig.paths.socket))
                } finally {
                    app.release()
                }
            }
        }

    @Test
    fun aLaunchedProcessIsOnItsOwn() {
        val dir = Files.createTempDirectory("npn-launch")
        try {
            val launcher =
                ProcessLauncher(
                    listOf("/bin/sh", "-c", "echo $$ > pid; ps -o sid= -p $$ > sid; pwd > pwd; sleep 0.3"),
                    dir,
                )
            val alive = launcher.launch()
            assertTrue(alive())
            runBlocking { withTimeout(10.seconds) { while (alive()) delay(20) } }
            assertEquals(dir.toRealPath().toString(), read(dir, "pwd"))
            if (listOf("/usr/bin/setsid", "/bin/setsid").any { Path.of(it).toFile().canExecute() }) {
                // The leader of a session of its own: the terminal's Ctrl-C never reaches it.
                assertEquals(read(dir, "pid"), read(dir, "sid"))
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun aLaunchedProcessGetsNoneOfWhatTheLauncherSetForItself() {
        val dir = Files.createTempDirectory("npn-launch")
        try {
            // What jpackage's launcher sets in the command's process: a launcher started with it
            // passes `--headless` to the JVM, which quits at once ("Unrecognized option").
            val inherited = System.getenv() + ("_JPACKAGE_LAUNCHER" to "set") + ("NPN_KEPT" to "kept")
            val launcher =
                ProcessLauncher(
                    listOf("/bin/sh", "-c", "echo \"${'$'}{_JPACKAGE_LAUNCHER-none} ${'$'}NPN_KEPT\" > env"),
                    dir,
                    inherited = inherited,
                )
            val alive = launcher.launch()
            runBlocking { withTimeout(10.seconds) { while (alive()) delay(20) } }
            assertEquals("none kept", read(dir, "env"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private companion object {
        const val HOUR_MILLIS = 3_600_000L
    }

    /** [args] asked of the host that listens, as a client asks it once. */
    private fun ask(
        rig: CliRig,
        vararg args: String,
    ): Answer {
        val io =
            CliIo(
                PrintStream(ByteArrayOutputStream()),
                PrintStream(ByteArrayOutputStream()),
                ByteArray(0).inputStream(),
                rig.dir,
            )
        return CliClient.ask(rig.paths.socket, args.toList(), io, NpnLog.None)
    }

    private fun read(
        dir: Path,
        name: String,
    ) = Files.readString(dir.resolve(name)).trim()
}
