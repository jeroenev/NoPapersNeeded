package dev.npn.cli

import dev.npn.core.settings.PlatformDirs
import dev.npn.core.settings.SettingsRepositoryImpl
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale

/** Where the app keeps what the command line shares with it; a test points them at a temp directory. */
class CliPaths(
    /** The app's data directory: every library's databases, the log and the lock. */
    val dataDir: Path,
    /** The device settings file, which names the library and holds the access mode. */
    val settingsFile: Path,
    /** The user's runtime directory, for a socket the data directory has no room for ([runtimeDir]). */
    private val runtimeDir: String? = runtimeDir(),
) {
    val lockFile: Path get() = dataDir.resolve("instance.lock")

    /** Held by whoever is starting the app in the background, or the app while it takes the library ([StartLock]). */
    val startLock: Path get() = dataDir.resolve("start.lock")

    /**
     * Where the running app listens for commands, in a folder only the user can open: in the data
     * directory, or where that path is longer than a socket's may be, in the runtime directory
     * under a name derived from the data directory.
     */
    val socket: Path
        get() {
            val inData = dataDir.resolve("cli").resolve(SOCKET)
            val runtime = runtimeDir?.ifBlank { null }
            if (fits(inData) || runtime == null) return inData
            val digest = MessageDigest.getInstance("SHA-256").digest(dataDir.toString().encodeToByteArray())
            val hex = digest.take(DIGEST_BYTES).joinToString("") { "%02x".format(Locale.ROOT, it) }
            val name = "no-papers-needed-$hex"
            return Path.of(runtime, name, SOCKET)
        }

    private fun fits(socket: Path) = socket.toString().encodeToByteArray().size <= MAX_SOCKET_PATH

    companion object {
        /** The app's own: what the app and a command line run by the user share. */
        fun default(): CliPaths =
            CliPaths(Path.of(PlatformDirs.appDataDir()), SettingsRepositoryImpl.defaultFile().toPath())

        private const val SOCKET = "cli.sock"

        /**
         * The user's runtime directory, the same for every process of the user's: `$XDG_RUNTIME_DIR`,
         * or where that is unset (cron, `su`) the folder systemd makes for the user, `/run/user/<uid>`.
         * In a Flatpak, the app's own folder in it, which every sandbox of the app shares; its root
         * is each sandbox's own.
         */
        internal fun runtimeDir(env: (String) -> String? = System::getenv): String? {
            val base =
                env("XDG_RUNTIME_DIR")?.ifBlank { null }
                    ?: userRuntimeDir()?.takeIf { Files.isDirectory(Path.of(it)) }
                    ?: return null
            return env("FLATPAK_ID")?.ifBlank { null }?.let { Path.of(base, "app", it).toString() } ?: base
        }

        /** `/run/user/<uid>`, this process's user's, read from what `/proc/self` belongs to. */
        private fun userRuntimeDir(): String? =
            try {
                "/run/user/${Files.getAttribute(Path.of("/proc/self"), "unix:uid")}"
            } catch (_: IOException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }

        /** A Unix domain socket's path, in bytes, without the terminating zero Linux keeps room for. */
        private const val MAX_SOCKET_PATH = 107
        private const val DIGEST_BYTES = 8
    }
}
