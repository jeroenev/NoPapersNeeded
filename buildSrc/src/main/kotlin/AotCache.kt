import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant

/**
 * What a jpackage app image needs to carry a JDK AOT cache (JEP 483/514): where its files are, the
 * launcher options that use it, and jar times that every package keeps.
 *
 * The JVM checks each jar's size and modification time against the ones it recorded, and starts
 * without the cache when one differs. Packaging tools write their own times, so the jars get
 * [JAR_TIME] before the cache is made and each package has to carry that time to the user's disk.
 */
object AotCache {
    const val FILE_NAME = "app.aot"

    /**
     * The epoch on Linux, the one time a Flatpak can have: OSTree stores no times and checks every
     * file out with this one. A Windows Installer cabinet starts at 1980 and counts in steps of two
     * seconds, so Windows gets a time that fits.
     */
    fun jarTime(windows: Boolean): Instant = if (windows) Instant.parse("2000-01-01T00:00:00Z") else Instant.EPOCH

    /** The directory jpackage keeps the jars and the launcher's configuration in. */
    fun appDir(
        image: File,
        windows: Boolean,
    ): File = image.resolve(if (windows) "app" else "lib/app")

    fun launcher(
        image: File,
        appName: String,
        windows: Boolean,
    ): File = image.resolve(if (windows) "$appName.exe" else "bin/$appName")

    fun stampJars(
        appDir: File,
        time: Instant,
    ) {
        val jars = appDir.listFiles { file -> file.extension == "jar" }.orEmpty()
        require(jars.isNotEmpty()) { "no jars in $appDir" }
        jars.forEach { Files.setLastModifiedTime(it.toPath(), FileTime.from(time)) }
    }

    /**
     * [cfg], a jpackage launcher configuration, with the options that start the app on its cache.
     * A JVM that cannot use the cache starts without it, but says so on stdout, where a command's
     * output goes (`no-papers-needed list --json`), so its cache messages are turned off.
     */
    fun launcherConfig(cfg: String): String {
        val section = "[JavaOptions]"
        val lines = cfg.lines()
        require(lines.count { it == section } == 1) { "the launcher configuration has no single $section section" }
        val options = listOf("-XX:AOTCache=\$APPDIR/$FILE_NAME", "-Xlog:aot*=off", "-Xlog:cds*=off")
        val added = listOf(section) + options.map { "java-options=$it" }
        return lines.flatMap { if (it == section) added else listOf(it) }.joinToString("\n")
    }

    /** [options] as `JAVA_TOOL_OPTIONS` takes them: split at spaces, except between double quotes. */
    fun toolOptions(options: List<String>): String = options.joinToString(" ") { "\"$it\"" }
}
