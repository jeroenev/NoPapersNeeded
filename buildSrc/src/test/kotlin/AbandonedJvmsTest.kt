import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** `gradle/stop-abandoned-jvms.sh --dry-run` over a made-up `/proc`: what it would stop. */
class AbandonedJvmsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val proc by lazy { folder.newFolder("proc") }

    @BeforeTest
    fun onLinuxOnly() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        process(pid = SYSTEMD, comm = "systemd", command = "/usr/lib/systemd/systemd --user", parent = 1)
        process(pid = GRADLE_DAEMON, command = "java GradleDaemon", parent = SYSTEMD)
    }

    @Test
    fun testProcessesWhoseBuildIsGoneAreStopped() {
        process(pid = 101, command = "java $WORKER", parent = SYSTEMD)
        process(pid = 102, command = "java $MINION 44217", parent = 1)

        assertEquals(setOf(101, 102), stopped())
    }

    @Test
    fun testProcessesOfALiveBuildStay() {
        process(pid = 101, command = "java $WORKER", parent = GRADLE_DAEMON)

        assertEquals(emptySet(), stopped())
    }

    @Test
    fun processesOutsideTheSliceStay() {
        process(pid = 101, command = "java $WORKER", parent = SYSTEMD, slice = "app.slice")

        assertEquals(emptySet(), stopped())
    }

    @Test
    fun aProcessThatOnlyNamesAWorkerStays() {
        process(pid = 101, comm = "bash", command = "bash -c pgrep $WORKER", parent = SYSTEMD)

        assertEquals(emptySet(), stopped())
    }

    @Test
    fun nothingIsStoppedWithoutASlice() {
        process(pid = 101, command = "java $WORKER", parent = SYSTEMD)

        assertEquals(emptySet(), stopped(slice = ""))
    }

    @Test
    fun aKotlinDaemonThatOnlyRefusedForHalfAnHourIsStopped() {
        kotlinDaemon(
            pid = 201,
            older = listOf(line(200, COMPILED)),
            current = listOf(line(29, ASKED), line(0, REFUSED)),
        )

        assertEquals(setOf(201), stopped())
    }

    @Test
    fun aKotlinDaemonStillCompilingItsLastSessionStays() {
        kotlinDaemon(
            pid = 201,
            older = listOf(line(200, COMPILED)),
            current = listOf(line(5, COMPILED), line(0, REFUSED)),
        )

        assertEquals(emptySet(), stopped())
    }

    @Test
    fun aKotlinDaemonWhoseLogDoesNotReachBackFarEnoughStays() {
        kotlinDaemon(pid = 201, older = emptyList(), current = listOf(line(10, REFUSED), line(0, REFUSED)))

        assertEquals(emptySet(), stopped())
    }

    @Test
    fun anIdleKotlinDaemonIsLeftToItsOwnTimeout() {
        kotlinDaemon(pid = 201, older = emptyList(), current = listOf(line(40, COMPILED)))

        assertEquals(emptySet(), stopped())
    }

    private fun stopped(slice: String = SLICE): Set<Int> {
        val run =
            ProcessBuilder("sh", File("../gradle/stop-abandoned-jvms.sh").path, "--dry-run")
                .redirectErrorStream(true)
                .apply {
                    environment()["NPN_PROC"] = proc.path
                    environment()["NPN_GRADLE_SLICE"] = slice
                }.start()
        val output = run.inputStream.bufferedReader().readText()
        assertEquals(0, run.waitFor(), output)
        return Regex("""\(pid (\d+)\)""").findAll(output).map { it.groupValues[1].toInt() }.toSet()
    }

    private fun process(
        pid: Int,
        command: String,
        parent: Int,
        comm: String = "java",
        slice: String = SLICE,
    ): File =
        File(proc, "$pid").apply {
            mkdirs()
            resolve("comm").writeText("$comm\n")
            resolve("cmdline").writeText(command.replace(' ', '\u0000') + "\u0000")
            resolve("status").writeText("Name:\t$comm\nPPid:\t$parent\n")
            resolve("cgroup").writeText("0::/user.slice/$slice/run-1.scope\n")
        }

    private fun kotlinDaemon(
        pid: Int,
        older: List<String>,
        current: List<String>,
    ) {
        val name = "kotlin-daemon.2026-12-23.07-48-47-236"
        folder.root.resolve("$name.01.log").writeText(older.joinToString("") { "$it\n" })
        val log = folder.root.resolve("$name.00.log").apply { writeText(current.joinToString("") { "$it\n" }) }
        val fds = process(pid, "java $KOTLIN --daemon-autoshutdownIdleSeconds=900", SYSTEMD).resolve("fd")
        fds.mkdirs()
        Files.createSymbolicLink(fds.resolve("19").toPath(), log.toPath())
    }

    private fun line(
        minutesAgo: Long,
        text: String,
    ): String = LocalDateTime.now().minusMinutes(minutesAgo).format(LOG_TIME) + " [compiler] INFO: $text"

    private companion object {
        const val SLICE = "npn-gradle.slice"
        const val SYSTEMD = 50
        const val GRADLE_DAEMON = 60
        const val WORKER = "worker.org.gradle.process.internal.worker.GradleWorkerMain"
        const val MINION = "org.pitest.mutationtest.execute.MutationTestMinion"
        const val KOTLIN = "org.jetbrains.kotlin.daemon.KotlinCompileDaemon"
        const val COMPILED = "Done with result 0"
        const val ASKED = "getDaemonJVMOptions: DaemonJVMOptions(maxMemory=2048M)"
        const val REFUSED = "Cannot perform operation, requested state: Alive > actual: LastSession"
        val LOG_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    }
}
