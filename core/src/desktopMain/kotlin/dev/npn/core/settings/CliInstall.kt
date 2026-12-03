package dev.npn.core.settings

import java.nio.file.Path

/**
 * This desktop install as its command line names it: its version and the command that starts it.
 * The launcher runs the command line with it, and the Settings screen shows its [invocation].
 */
data class CliInstall(
    val version: String,
    /** The command that starts this install, as a user types it. */
    val invocation: String,
    /**
     * The command that starts this install again, word by word, for the app in the background; null
     * where none is known (a build run some other way), so every command opens the library itself.
     * In a Flatpak, the launcher inside the sandbox: a process the command starts in a session of its
     * own outlives the command's sandbox, as it would outside one.
     */
    val relaunch: List<String>? = null,
) {
    companion object {
        /** The command line's own name, as its help and skill write it. */
        const val PROGRAM = "no-papers-needed"

        /**
         * This install, from what each package leaves in the environment: the Flatpak's app id, the
         * AppImage's own path, jpackage's launcher (deb, rpm), or the jar `java -jar` runs.
         */
        fun detect(
            version: String,
            env: (String) -> String? = System::getenv,
            property: (String) -> String? = System::getProperty,
            java: () -> String? = {
                ProcessHandle
                    .current()
                    .info()
                    .command()
                    .orElse(null)
            },
        ): CliInstall {
            val jar =
                CliInstall::class.java.protectionDomain
                    ?.codeSource
                    ?.location
                    // The file's own path: a URL's path would spell a space %20.
                    ?.let { Path.of(it.toURI()).toString() }
                    ?.takeIf { it.endsWith(".jar") && property(LAUNCHER) == null }
            val flatpak = env("FLATPAK_ID")?.ifBlank { null }
            // The AppImage file, never the launcher inside its mount, which goes when this command ends.
            val program = env("APPIMAGE")?.ifBlank { null } ?: property(LAUNCHER)?.ifBlank { null }
            val invocation =
                flatpak?.let { "flatpak run ${shellQuoted(it)}" }
                    ?: program?.let(::shellQuoted)
                    ?: jar?.let { "java -jar ${shellQuoted(it)}" }
                    ?: PROGRAM
            val relaunch =
                when {
                    flatpak != null -> listOf(program ?: FLATPAK_LAUNCHER)
                    program != null -> listOf(program)
                    jar != null -> java()?.let { listOf(it, "-Duser.home=${property("user.home")}", "-jar", jar) }
                    else -> null
                }
            return CliInstall(version, invocation, relaunch)
        }

        /**
         * How the user starts this install's command line, or null where it has none: Windows, whose
         * launcher has no console yet.
         */
        fun invocation(version: String): String? = if (PlatformDirs.isWindows) null else detect(version).invocation

        /** [word] as a shell reads it back as one word: as it is where that is safe, else in single quotes. */
        fun shellQuoted(word: String): String =
            if (word.isNotEmpty() && word.all { it.isLetterOrDigit() || it in SAFE }) {
                word
            } else {
                "'" + word.replace("'", "'\\''") + "'"
            }

        /** The launcher jpackage started this app from, which jpackage names in this property. */
        private const val LAUNCHER = "jpackage.app-path"

        private const val SAFE = "_-./+=:,@%"

        /** Where the Flatpak manifest links the launcher, for a sandbox that does not name it. */
        private const val FLATPAK_LAUNCHER = "/app/bin/$PROGRAM"
    }
}
