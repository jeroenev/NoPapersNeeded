import org.gradle.api.GradleException
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant

/**
 * What a Linux jpackage app image needs to carry a JDK AOT cache (JEP 483/514): where its files are, the
 * launcher options that use it, and jar times that every package keeps.
 *
 * The JVM checks each jar's size and modification time against the ones it recorded, and starts
 * without the cache when one differs. Packaging tools write their own times, so the jars get
 * [JAR_TIME] before the cache is made and each package has to carry that time to the user's disk.
 */
object AotCache {
    const val FILE_NAME = "app.aot"
    private const val MIN_RUNTIME = "25.0.5"

    /**
     * The one time a Flatpak can have: OSTree stores no times and checks every file out with this one.
     */
    val JAR_TIME: Instant = Instant.EPOCH

    /** The directory jpackage keeps the jars and the launcher's configuration in. */
    fun appDir(image: File): File = image.resolve("lib/app")

    fun launcher(
        image: File,
        appName: String,
    ): File = image.resolve("bin/$appName")

    /**
     * Refuses the runtime of [image] when it is older than [MIN_RUNTIME]: such a JVM keeps compiled
     * code in the cache without checking that the processor it starts on can run it (JDK-8388703), so
     * a package made on one machine can crash at start on another.
     */
    fun checkRuntime(image: File) {
        val release = image.resolve("lib/runtime/release")
        val version =
            release
                .takeIf { it.isFile }
                ?.readLines()
                ?.firstNotNullOfOrNull { Regex("JAVA_VERSION=\"(.+)\"").matchEntire(it)?.groupValues?.get(1) }
                ?: throw GradleException("No Java version in $release")
        if (Runtime.Version.parse(version) < Runtime.Version.parse(MIN_RUNTIME)) {
            throw GradleException(
                "The packaged Java runtime is $version. An AOT cache made by one older than $MIN_RUNTIME can crash " +
                    "the app at start on another processor: install a newer JDK, or build without the cache with " +
                    "-Pnpn.aot.skip=true",
            )
        }
    }

    fun stampJars(appDir: File) {
        val jars = appDir.listFiles { file -> file.extension == "jar" }.orEmpty()
        require(jars.isNotEmpty()) { "no jars in $appDir" }
        jars.forEach { Files.setLastModifiedTime(it.toPath(), FileTime.from(JAR_TIME)) }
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
