package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.CliInstall
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnJson
import dev.npn.core.util.NpnLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.DeserializationStrategy
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.streams.asSequence
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What one command line printed and how it ended. */
class Ran(
    val code: Int,
    val out: String,
    val err: String,
    val outBytes: ByteArray,
) {
    override fun toString() = "exit $code\n--- stdout\n$out\n--- stderr\n$err"

    /** Stdout as JSON, once the command succeeded. */
    fun <T> json(serializer: DeserializationStrategy<T>): T {
        assertEquals(0, code, toString())
        return parsed(serializer)
    }

    /** Stdout as JSON, however the command ended. */
    fun <T> parsed(serializer: DeserializationStrategy<T>): T = NpnJson.Lenient.decodeFromString(serializer, out)

    /** The lines stdout holds, blank ones left out. */
    val lines: List<String> get() = out.lines().filter { it.isNotBlank() }

    /** This, once the command ended with [exit]; a failure names [case] where one is given. */
    internal fun exits(
        exit: Exit = Exit.OK,
        case: Any? = null,
    ): Ran = apply { assertEquals(exit.code, code, listOfNotNull(case, this).joinToString("\n")) }

    /** What `status --json` printed, once it succeeded. */
    internal fun status(): StatusJson = json(StatusJson.serializer())

    /** The documents a `--json` read printed, once it succeeded. */
    internal fun documents(): DocumentsJson = json(DocumentsJson.serializer())

    /** What a `--json` command printed of each item, once it ended with [exit]. */
    internal fun results(exit: Exit = Exit.OK): ResultsJson = exits(exit).parsed(ResultsJson.serializer())

    /** The error a `--json` command printed on stderr, once it ended with [exit], which the error names. */
    internal fun error(exit: Exit): ErrorJson {
        exits(exit)
        val error = NpnJson.Lenient.decodeFromString(ErrorJson.serializer(), err)
        assertEquals(exit.wire, error.error.code, toString())
        return error
    }
}

/** A command's streams in memory, [stdin] its input: what it printed comes back as a [Ran]. */
internal class Captured(
    cwd: Path,
    stdin: InputStream = ByteArray(0).inputStream(),
) {
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    val io = CliIo(PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8), stdin, cwd)

    fun ran(code: Int) = Ran(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8), out.toByteArray())
}

/**
 * A client of the host that listens on a socket, speaking the frames itself rather than through
 * [CliClient]: for a test that stops partway, or says what no client says.
 */
internal class RawClient private constructor(
    private val channel: SocketChannel,
) : AutoCloseable {
    private val input = DataInputStream(Channels.newInputStream(channel))
    private val output = DataOutputStream(Channels.newOutputStream(channel))

    /** Ask for [argv], in [protocol]. */
    fun request(
        argv: List<String>,
        protocol: Int = PROTOCOL,
    ) = Frame.write(output, Frame.REQUEST, Request(protocol, argv, "/").encode())

    /** The next frame the host sends: its type and body. */
    fun read(): Pair<Byte, ByteArray> = Frame.read(input)

    /** Read the next frames, which must be of [types], in order. */
    fun expect(vararg types: Byte) = types.forEach { assertEquals(it, read().first) }

    fun stdin(bytes: ByteArray) = Frame.write(output, Frame.STDIN, bytes)

    /** Read frames up to the command's exit: its code. */
    fun exitCode(): Int {
        while (true) {
            val (type, body) = read()
            if (type == Frame.EXIT) return DataInputStream(body.inputStream()).readInt()
        }
    }

    /** What the client reads next: the host closing the connection. */
    suspend fun closedByTheHost() =
        assertFailsWith<EOFException> {
            withTimeout(10.seconds) { runInterruptible(Dispatchers.IO) { read() } }
        }

    override fun close() = channel.close()

    companion object {
        fun connect(socket: Path): RawClient {
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            var connected = false
            try {
                channel.connect(UnixDomainSocketAddress.of(socket))
                connected = true
            } finally {
                if (!connected) channel.close()
            }
            return RawClient(channel)
        }
    }
}

/** A test of its own [CliRig], deleted after [block]. */
fun rigTest(block: suspend CoroutineScope.(CliRig) -> Unit) = runBlocking { CliRig().use { block(it) } }

/** [block] with a temp folder named from [prefix], deleted after it. */
inline fun <T> withTempDir(
    prefix: String,
    block: (Path) -> T,
): T {
    val dir = Files.createTempDirectory(prefix)
    return try {
        block(dir)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

/** The command line that runs [main]'s `main` in a JVM of its own, on this one's class path, with [args]. */
internal fun javaCommand(
    main: Class<*>,
    vararg args: String,
): List<String> =
    listOf(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp",
        System.getProperty("java.class.path"),
        main.name,
        *args,
    )

/**
 * A device for the command line to run on, in a temp folder: the app's data folder, its settings
 * file and a library folder, so [run] goes through the real [runCli] as a user's shell does.
 */
class CliRig : AutoCloseable {
    val dir: Path = Files.createTempDirectory("npn-cli")
    val library: Path = Files.createDirectories(dir.resolve("library"))
    val paths =
        CliPaths(dataDir = dir.resolve("data"), settingsFile = dir.resolve("config").resolve("settings.properties"))
    val install = CliInstall(version = "1.2.3", invocation = PROGRAM)

    /** The device settings, as a process of the app reads them. */
    fun settings() = SettingsRepositoryImpl(NpnLog.None, paths.settingsFile.toFile())

    /** Save the device settings: this library, with [access] as the command line's mode. */
    suspend fun allow(access: CliAccess) {
        Files.createDirectories(paths.settingsFile.parent)
        settings().edit {
            it.copy(libraryLocation = library.toString(), cliAccess = access)
        }
    }

    /**
     * [args] as a user's shell runs them. With a [launcher], exactly so: through the app that
     * listens, or the app in the background it starts. Without, a command that needs the library
     * runs on the app that listens, and where none does, on the library opened in this process
     * ([DirectHost]): the commands' own tests, which need no process around them.
     */
    internal suspend fun run(
        vararg args: String,
        stdin: ByteArray = ByteArray(0),
        cwd: Path = dir,
        launcher: HeadlessLauncher? = null,
        /** False: as the real command line does without a [launcher], never opening the library here. */
        direct: Boolean = launcher == null,
    ): Ran {
        val captured = Captured(cwd, stdin.inputStream())
        val code =
            if (!direct) {
                runCli(args.toList(), install, paths, captured.io, NpnLog.None, launcher)
            } else {
                runCli(args.toList(), install, paths, captured.io, NpnLog.None, null) { argv, streams ->
                    (CliClient.ask(paths.socket, argv, streams, NpnLog.None) as? Answer.Ran)?.code
                        ?: direct(argv, streams)
                }
            }
        return captured.ran(code)
    }

    /** `import -` of [bytes] named [name], with `--json`. */
    internal suspend fun importStdin(
        name: String,
        bytes: ByteArray,
    ): Ran = run("import", "--name", name, "-", "--json", stdin = bytes)

    /** [argv] on the library opened in this process for it, and closed again. */
    private suspend fun direct(
        argv: List<String>,
        io: CliIo,
        reads: (LibraryReads) -> LibraryReads = { it },
        writes: (LibraryWrites) -> LibraryWrites = { it },
    ): Int {
        val settings = settings()
        val host = DirectHost(paths, settings)
        val gate =
            object : LibraryGate {
                override suspend fun <T> reading(block: suspend (LibraryReads) -> T): T =
                    host.gate.reading { block(reads(it)) }

                override suspend fun <T> writing(block: suspend (LibraryWrites) -> T): T =
                    host.gate.writing { block(writes(it)) }
            }
        val mode = settings.settings.value.cliAccess
        return try {
            withOutputChecked(CliHost.execute(argv, CliContext(io, mode, install, gate, NpnLog.None, Host.COMMAND)), io)
        } finally {
            host.close()
        }
    }

    /**
     * [args] run on the library opened in this process, as [run] does without an app, but with what
     * the gate hands a command passed through [reads] and [writes] first: a test's stand-in for a
     * library that refuses changes, or a facet that fails.
     */
    internal suspend fun runWrapped(
        vararg args: String,
        stdin: ByteArray = ByteArray(0),
        reads: (LibraryReads) -> LibraryReads = { it },
        writes: (LibraryWrites) -> LibraryWrites = { it },
    ): Ran {
        val captured = Captured(dir, stdin.inputStream())
        return captured.ran(direct(args.toList(), captured.io, reads, writes))
    }

    /** [block] on the library as a write command gets it, for a test to set up what no command makes. */
    internal suspend fun <T> withLibrary(block: suspend (LibraryWrites) -> T): T {
        val host = DirectHost(paths, settings())
        return try {
            host.gate.writing(block)
        } finally {
            host.close()
        }
    }

    /** Wait until the socket a host listens on is there, or until it is gone. */
    suspend fun awaitSocket(
        exists: Boolean = true,
        timeout: Duration = 10.seconds,
    ) = withTimeout(timeout) { while (Files.exists(paths.socket) != exists) delay(20) }

    /** A raw client of the host that listens. */
    internal fun connect(): RawClient = RawClient.connect(paths.socket)

    /** A raw client of the host that listens, which asked for [argv] and was told it started (closed where not). */
    internal fun started(vararg argv: String): RawClient {
        val client = connect()
        var started = false
        try {
            client.request(argv.toList())
            client.expect(Frame.ACCEPTED)
            started = true
        } finally {
            if (!started) client.close()
        }
        return client
    }

    /** A raw client of the host that listens, whose `import -` named [name] waits for its stdin. */
    internal fun importWaitingForStdin(name: String): RawClient =
        started("import", "--name", name, "-").also { it.expect(Frame.NEED_STDIN) }

    /** Whether no process has the library: a holder of this process can take the lock (and gives it back). */
    fun libraryFree(): Boolean {
        val lock = ProcessLock(paths.lockFile)
        if (lock.claim() != ProcessLock.Claim.TAKEN) return false
        lock.release()
        return true
    }

    /**
     * A library with two documents in it, imported by the command line itself in read-write mode: a
     * bill tagged `invoice` with `correspondent=Acme`, and a letter with neither. Their ids.
     */
    suspend fun twoDocuments(): Pair<String, String> {
        allow(CliAccess.READ_WRITE)
        val bill = outside("bill.pdf", pdf("Water bill for March"))
        val letter = outside("letter.pdf", pdf("A letter from the dentist"))
        val imported =
            run("import", bill.toString(), "--tag", "invoice", "--set", "correspondent=Acme", "--json").results()
        val second = run("import", letter.toString(), "--json").results()
        return checkNotNull(imported.results.single().id) to checkNotNull(second.results.single().id)
    }

    /** The documents `list --json` shows now, by id. */
    internal suspend fun listed(vararg options: String): Map<String, DocumentJson> =
        run("list", "--json", *options).documents().documents.associateBy { it.id }

    /** A file outside the library, as a user's download is. */
    fun outside(
        name: String,
        bytes: ByteArray,
    ): Path = dir.resolve(name).also { Files.write(it, bytes) }

    /**
     * Every file under the library folder with the hash of its bytes: what a command that only reads
     * must leave exactly as it was.
     */
    fun libraryState(): Map<String, String> =
        Files.walk(library).use { files ->
            files
                .asSequence()
                .filter { it.isRegularFile() }
                .associate { it.relativeTo(library).toString() to sha256(it.readBytes()) }
        }

    override fun close() {
        dir.toFile().deleteRecursively()
    }

    companion object {
        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** A one-page PDF with [text] on it, as its own text layer. */
        fun pdf(text: String): ByteArray =
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { content ->
                    content.beginText()
                    content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                    content.newLineAtOffset(72f, 720f)
                    content.showText(text)
                    content.endText()
                }
                ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
            }
    }
}

/**
 * The library opened in this process when a command first asks the gate for it, as the app in the
 * background opens it, and closed by [close]: the commands' tests run on it without a process
 * around them. It takes no lock, as no other process of a test's touches its folders.
 */
internal class DirectHost(
    private val paths: CliPaths,
    private val settings: SettingsRepositoryImpl,
) {
    private var open: OwnSession? = null

    val gate: LibraryGate = SessionGate({ settings.settings.value.cliAccess }) { library() }

    private suspend fun library(): OpenLibrary {
        open?.let { return it.library }
        val location = checkNotNull(settings.settings.value.libraryLocation) { "The rig sets a library up" }
        return OwnSession.open(paths, settings, location, NpnLog.None, Dispatchers.Default).also { open = it }.library
    }

    suspend fun close() {
        open?.close(NpnLog.None)
        open = null
    }
}
