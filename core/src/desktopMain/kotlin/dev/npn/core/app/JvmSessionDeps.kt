package dev.npn.core.app

import dev.npn.core.ai.AiPriceSource
import dev.npn.core.db.deviceDatabase
import dev.npn.core.db.npnDatabase
import dev.npn.core.fs.JvmLibraryFileSystem
import dev.npn.core.fs.PathExternalIo
import dev.npn.core.mail.JakartaMailTransport
import dev.npn.core.mail.MailTransport
import dev.npn.core.mail.PdfBoxMailPdfRenderer
import dev.npn.core.mail.UnsupportedMailTransport
import dev.npn.core.ocr.OcrEngine
import dev.npn.core.ocr.TesseractCliEngine
import dev.npn.core.pdf.DirThumbnailStore
import dev.npn.core.pdf.PdfBoxEngine
import dev.npn.core.pdf.renderParallelism
import dev.npn.core.secrets.SecretKind
import dev.npn.core.secrets.desktopSecretStore
import dev.npn.core.settings.AppDirs
import dev.npn.core.settings.PlatformDirs
import dev.npn.core.settings.SessionSettings
import dev.npn.core.sync.CloudSetup
import dev.npn.core.sync.DirectoryStaging
import dev.npn.core.sync.RcloneLaunch
import dev.npn.core.sync.RcloneTransport
import dev.npn.core.sync.SyncTransport
import dev.npn.core.util.EpochClock
import dev.npn.core.util.JvmLog
import dev.npn.core.util.NpnLog
import dev.npn.core.util.RotatingLogFile
import dev.npn.core.util.SystemEpochClock
import dev.npn.core.xmp.PdfBoxXmpIO
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.time.Duration

/**
 * The one place that knows how to wire a library folder on a plain JVM: java.nio filesystem,
 * PDFBox, Tesseract, a Room index under [dirs]. Every JVM host — the desktop app, a headless
 * service, a test rig — builds its [SessionDeps] here and then calls [openSession]; opening,
 * starting and closing stay with the caller, because each host owns that lifecycle differently.
 *
 * Platform adapters default to the production ones and are parameters only so a host can swap
 * the pieces that legitimately vary (a test's no-op OCR engine, a fixed clock, the app's
 * [DesktopLog] in place of plain stderr). The index
 * database is `index.db` under [AppDirs.dbDir], with this device's own state in `device.db` beside
 * it — two sessions over one folder (two "devices") therefore need two [AppDirs], which is also
 * what keeps their device identities apart.
 */
fun jvmSessionDeps(
    libraryRoot: Path,
    dirs: AppDirs,
    scope: CoroutineScope,
    settings: SessionSettings,
    clock: EpochClock = SystemEpochClock,
    installationId: String,
    ocrEngine: OcrEngine = TesseractCliEngine(),
    log: NpnLog = JvmLog(),
    /**
     * The bundled rclone by default, with an app-private config file and cache, so the user's own
     * `~/.config/rclone/rclone.conf` is never touched.
     */
    syncTransport: SyncTransport? = RcloneTransport(desktopRclone()),
    /** Derived from [syncTransport] unless a host wires a setup engine of its own. */
    syncSetup: CloudSetup? = (syncTransport as? RcloneTransport)?.setup,
    /** Where current model prices come from; the app passes the network one, tests none. */
    priceSource: AiPriceSource? = null,
    /** How email is fetched; [UnsupportedMailTransport] for a host that never polls the mailbox. */
    mailTransport: MailTransport = JakartaMailTransport(),
): SessionDeps =
    SessionDeps(
        fs = JvmLibraryFileSystem(libraryRoot, PathExternalIo),
        db = npnDatabase(File(dirs.dbDir, "index.db")),
        deviceDb = deviceDatabase(File(dirs.dbDir, "device.db")),
        pdfEngine = PdfBoxEngine(),
        ocrEngine = ocrEngine,
        xmpIO = PdfBoxXmpIO(),
        thumbnailStore = DirThumbnailStore(dirs.thumbsDir),
        renderParallelism = renderParallelism(max = 4),
        // On Windows an open file keeps its folder from being renamed and can keep a sync tool from
        // replacing it, so there a document is open only while a page of it is drawn.
        keepViewedOpen = if (PlatformDirs.isWindows) Duration.ZERO else KEEP_VIEWED_OPEN,
        scope = scope,
        settings = settings,
        log = log,
        clock = clock,
        installationId = installationId,
        syncTransport = syncTransport,
        syncSetup = syncSetup,
        syncStaging = DirectoryStaging(Path.of(dirs.syncDir)),
        mailTransport = mailTransport,
        mailCredentials = desktopSecretStore(SecretKind.MAIL_PASSWORD),
        mailPdfRenderer = PdfBoxMailPdfRenderer(),
        priceSource = priceSource,
    )

/**
 * The bundled rclone (or `rclone` on PATH when this build ships none), with its config file and
 * cache in the app's data directory. Both directories are made up front, so rclone never has to
 * make them and never falls back to the user's own. Every library's engine and the onboarding's
 * setup engine share it, so a remote set up before a library is open is there once one opens.
 */
fun desktopRclone(): RcloneLaunch {
    val home = File(PlatformDirs.appDataDir()).apply { mkdirs() }
    return RcloneLaunch(
        binary = bundledRcloneBinary() ?: "rclone",
        configPath = File(home, "rclone.conf").path,
        cacheDir = File(home, "rclone-cache").apply { mkdirs() }.path,
    )
}

/**
 * The desktop app's one log, shared by everything in the process: stderr plus `npn.log` in the
 * app's directory under the platform data home, beside every library's own directory, so a user
 * report has one file to attach whichever library was open.
 */
object DesktopLog : NpnLog {
    private val file = JvmLog(Path.of(PlatformDirs.appDataDir(), "npn.log"))

    override fun log(
        level: NpnLog.Level,
        message: String,
        error: Throwable?,
    ) = file.log(level, message, error)

    /** The recent log, and the previous file when it is short, for the diagnostics bundle. */
    fun tail(maxBytes: Long = RotatingLogFile.DEFAULT_TAIL_BYTES): String = file.tail(maxBytes)
}

/**
 * The app's log file alone, without stderr: what a command-line host logs to, whose stderr is its
 * caller's. The same `npn.log` under [dataDir] as [DesktopLog]'s.
 */
fun desktopFileLog(dataDir: String = PlatformDirs.appDataDir()): NpnLog =
    JvmLog(Path.of(dataDir, "npn.log"), stderr = PrintStream(OutputStream.nullOutputStream()))
