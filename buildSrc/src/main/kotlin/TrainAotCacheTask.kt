import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * Copies the jpackage app image and adds a JDK AOT cache to the copy, which every package is then
 * built from: classes already loaded and linked, so the app starts faster and in less memory.
 *
 * The cache is made by running the app itself once (`AotTraining` in desktopApp closes it): on a
 * copy of [library], with a home, settings and app data of its own, and on Linux on an Xvfb display
 * of its own with nothing of the caller's environment, so it reads and writes no user data and needs
 * no desktop. The task fails when the finished image does not start on its cache.
 *
 * Compose's `AotMode.AotPrebuild` does the same for the `release` build type only, which these
 * packages do not use. It also runs the app in the caller's environment, takes the jars' times as
 * they are, and adds the JRE's own CDS archives, which `-XX:+UseCompactObjectHeaders` cannot use.
 */
@DisableCachingByDefault(because = "Large output that only the machine building packages needs")
abstract class TrainAotCacheTask : DefaultTask() {
    /** The directory holding the app image, itself a directory named [appName]. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val appImages: DirectoryProperty

    /** The library the training run opens; it works on a copy. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val library: DirectoryProperty

    @get:Input
    abstract val appName: Property<String>

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    private val windows = System.getProperty("os.name").startsWith("Windows")

    @TaskAction
    fun train() {
        val name = appName.get()
        val out = outDir.get().asFile
        out.deleteRecursively()
        val image = out.resolve(name)
        TreeCopy.keepingModes(appImages.get().asFile.resolve(name), image)

        val appDir = AotCache.appDir(image, windows)
        AotCache.stampJars(appDir, AotCache.jarTime(windows))
        val launcher = AotCache.launcher(image, name, windows)
        val cache = appDir.resolve(AotCache.FILE_NAME)

        temporaryDir.deleteRecursively()
        val sandbox = Sandbox(temporaryDir, windows)
        sandbox.openOnStart(library.get().asFile)
        val recording = temporaryDir.resolve("recording.aotconf")
        val record =
            listOf(
                "-XX:AOTMode=record",
                "-XX:AOTConfiguration=$recording",
                "-Dcompose.aot.training-run=true",
            )
        val create = listOf("-XX:AOTMode=create", "-XX:AOTConfiguration=$recording", "-XX:AOTCache=$cache")

        withDisplay { display -> sandbox.run("record", launcher, record, display) }
        // Reads only the recording and the jars: the JVM exits before the app's main.
        sandbox.run("create", launcher, create)
        if (!cache.isFile) throw GradleException("The JVM wrote no AOT cache; see ${sandbox.log("create")}")

        val cfg = appDir.resolve("$name.cfg")
        cfg.writeText(AotCache.launcherConfig(cfg.readText()))
        // AOTMode=on makes the JVM exit instead of starting without the cache.
        sandbox.run("check", launcher, listOf("-XX:AOTMode=on"), arguments = listOf("version"))
        // As large as the cache, and of no use once that is made.
        recording.delete()
        logger.lifecycle("AOT cache of ${cache.length() / BYTES_PER_MB} MB added to $image")
    }

    /** Runs [block] with the name of a display: an Xvfb of its own on Linux, the desktop's on Windows. */
    private fun withDisplay(block: (String?) -> Unit) {
        if (windows) return block(null)
        val log = temporaryDir.resolve("xvfb.log")
        val xvfb =
            try {
                // Xvfb picks a free display and writes its number to file descriptor 1.
                ProcessBuilder("Xvfb", "-displayfd", "1", "-screen", "0", "1600x1000x24", "-nolisten", "tcp")
                    .redirectError(log)
                    .start()
            } catch (e: IOException) {
                throw GradleException(
                    "The desktop packages' AOT cache is recorded on a virtual display: install Xvfb " +
                        "(the `xvfb` package), or build without the cache with -Pnpn.aot.skip=true",
                    e,
                )
            }
        try {
            val display = xvfb.inputStream.bufferedReader().readLine()
            block(":" + (display ?: throw GradleException("Xvfb did not start; see $log")))
        } finally {
            xvfb.destroy()
            xvfb.waitFor()
        }
    }

    private companion object {
        const val BYTES_PER_MB = 1_000_000
    }
}

/** The home, settings and app data the training run gets in place of the user's, under [root]. */
private class Sandbox(
    private val root: File,
    private val windows: Boolean,
) {
    private val home = root.resolve("home").apply { mkdirs() }
    private val config = root.resolve("config").apply { mkdirs() }
    private val data = root.resolve("data").apply { mkdirs() }

    fun log(step: String): File = root.resolve("$step.log")

    /** Settings that open a copy of [library] and look for no update (`SettingsKeys` in core). */
    fun openOnStart(library: File) {
        val copy = root.resolve("library")
        TreeCopy.keepingModes(library, copy)
        val settings = Properties()
        settings["libraryLocation"] = copy.absolutePath
        settings["updateCheckEnabled"] = "false"
        val file = config.resolve("no-papers-needed/settings.properties").apply { parentFile.mkdirs() }
        file.outputStream().use { settings.store(it, null) }
    }

    fun run(
        step: String,
        launcher: File,
        jvmOptions: List<String>,
        display: String? = null,
        arguments: List<String> = emptyList(),
    ) {
        val builder =
            ProcessBuilder(listOf(launcher.absolutePath) + arguments)
                .directory(root)
                .redirectErrorStream(true)
                .redirectOutput(log(step))
        val environment = builder.environment()
        if (windows) {
            // Windows programs need much of the environment (SystemRoot and so on), so it stays.
            environment.keys.removeAll(JVM_OPTION_VARIABLES)
            environment["APPDATA"] = config.path
            environment["LOCALAPPDATA"] = data.path
            environment["USERPROFILE"] = home.path
        } else {
            val path = environment["PATH"]
            environment.clear()
            path?.let { environment["PATH"] = it }
            environment["HOME"] = home.path
            environment["XDG_CONFIG_HOME"] = config.path
            environment["XDG_DATA_HOME"] = data.path
            environment["XDG_CACHE_HOME"] = root.resolve("cache").path
            environment["LANG"] = "C.UTF-8"
            display?.let { environment["DISPLAY"] = it }
        }
        // The JVM takes user.home from the account, not from the environment.
        environment["JAVA_TOOL_OPTIONS"] = AotCache.toolOptions(jvmOptions + "-Duser.home=$home")

        val process = builder.start()
        val ended = process.waitFor(LIMIT_MINUTES, TimeUnit.MINUTES)
        if (!ended) stop(process, log(step))
        if (!ended || process.exitValue() != 0) {
            val how = if (ended) "exited with ${process.exitValue()}" else "took over $LIMIT_MINUTES minutes"
            // The Windows launcher has no console, so what the app says is only in its own log.
            val logs = listOf(data.resolve("no-papers-needed/npn.log"), log(step)).filter { it.isFile }
            val said = logs.joinToString("\n") { "--- $it\n" + it.readLines().takeLast(LOG_TAIL).joinToString("\n") }
            throw GradleException("AOT cache, step '$step': the app $how\n$said")
        }
    }

    /** Ends a run that hangs, its threads added to [log]. On Windows the app is a child process of its launcher. */
    private fun stop(
        process: Process,
        log: File,
    ) {
        val processes = listOf(process.toHandle()) + process.descendants().toList()
        val jcmd = File(System.getProperty("java.home"), if (windows) "bin/jcmd.exe" else "bin/jcmd")
        for (each in processes) {
            ProcessBuilder(jcmd.path, "${each.pid()}", "Thread.print")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                .start()
                .waitFor(JCMD_LIMIT_SECONDS, TimeUnit.SECONDS)
        }
        processes.forEach { it.destroyForcibly() }
        process.waitFor()
    }

    private companion object {
        const val LIMIT_MINUTES = 3L
        const val JCMD_LIMIT_SECONDS = 20L
        const val LOG_TAIL = 400
        val JVM_OPTION_VARIABLES = setOf("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS")
    }
}
