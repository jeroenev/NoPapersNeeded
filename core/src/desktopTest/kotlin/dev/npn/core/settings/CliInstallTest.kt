package dev.npn.core.settings

import kotlin.test.Test
import kotlin.test.assertEquals

/** How the command line names this install to the user's shell, and how it starts the app in the background. */
class CliInstallTest {
    @Test
    fun theInvocationIsOneWordToTheShell() {
        assertEquals("/opt/npn/bin/no-papers-needed", CliInstall.shellQuoted("/opt/npn/bin/no-papers-needed"))
        assertEquals("'/home/me/My Apps/npn.AppImage'", CliInstall.shellQuoted("/home/me/My Apps/npn.AppImage"))
        assertEquals("'/tmp/it'\\''s'", CliInstall.shellQuoted("/tmp/it's"))
        val detected = CliInstall.detect("1.0", env = { if (it == "APPIMAGE") "/home/me/My Apps/n.AppImage" else null })
        assertEquals("'/home/me/My Apps/n.AppImage'", detected.invocation)
    }

    @Test
    fun aFlatpakStartsTheAppInTheBackgroundFromItsLauncherInTheSandbox() {
        val launcher = "/app/lib/no-papers-needed/bin/no-papers-needed"
        val detected =
            CliInstall.detect(
                "1.0",
                env = { if (it == "FLATPAK_ID") "io.example.App" else null },
                property = { if (it == "jpackage.app-path") launcher else null },
            )
        assertEquals("flatpak run io.example.App", detected.invocation)
        // In a session of its own (the command line's ProcessLauncher), it outlives the command's sandbox.
        assertEquals(listOf(launcher), detected.relaunch)
        val unnamed = CliInstall.detect("1.0", env = { if (it == "FLATPAK_ID") "io.example.App" else null })
        assertEquals(listOf("/app/bin/no-papers-needed"), unnamed.relaunch)
    }
}
