package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.SettingsRepositoryImpl
import dev.npn.core.util.NpnLog
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.streams.asSequence

/** What one command line printed and how it ended. */
class Ran(
    val code: Int,
    val out: String,
    val err: String,
    val outBytes: ByteArray,
) {
    override fun toString() = "exit $code\n--- stdout\n$out\n--- stderr\n$err"
}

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

    /** Save the device settings: this library, with [access] as the command line's mode. */
    suspend fun allow(access: CliAccess) {
        Files.createDirectories(paths.settingsFile.parent)
        SettingsRepositoryImpl(NpnLog.None, paths.settingsFile.toFile()).edit {
            it.copy(libraryLocation = library.toString(), cliAccess = access)
        }
    }

    internal suspend fun run(
        vararg args: String,
        stdin: ByteArray = ByteArray(0),
        cwd: Path = dir,
        /** How it starts the app in the background; none, as a Flatpak, opens the library itself. */
        launcher: HeadlessLauncher? = null,
    ): Ran {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val io =
            CliIo(
                PrintStream(out, true, Charsets.UTF_8),
                PrintStream(err, true, Charsets.UTF_8),
                stdin.inputStream(),
                cwd,
            )
        val code = runCli(args.toList(), install, paths, io, NpnLog.None, launcher)
        return Ran(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8), out.toByteArray())
    }

    /**
     * Whether no process has the library: this one can take the lock (and gives it back), and the
     * file names no holder.
     */
    fun libraryFree(): Boolean {
        if (!SingleInstance.claim(paths.lockFile, SingleInstance.Holder.COMMAND) {}) return false
        SingleInstance.release()
        return SingleInstance.holder(paths.lockFile) == null
    }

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
