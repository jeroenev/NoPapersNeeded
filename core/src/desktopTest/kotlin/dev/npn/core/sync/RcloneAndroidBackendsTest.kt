package dev.npn.core.sync

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import java.io.File
import kotlin.test.Test

/**
 * The APK's rclone is compiled with the backends `androidApp/rclone/main.go` imports. The wizard
 * leaves out a provider its engine does not ship, so one missing there would vanish from phones
 * without an error.
 */
class RcloneAndroidBackendsTest {
    @Test
    fun theAndroidEngineShipsEveryOfferedBackendAndTheLocalOne() {
        val main =
            generateSequence(File("").absoluteFile) { it.parentFile }
                .map { File(it, "androidApp/rclone/main.go") }
                .first { it.isFile }
        val shipped = Regex("rclone/backend/(\\w+)\"").findAll(main.readText()).map { it.groupValues[1] }.toList()

        shipped shouldContainExactlyInAnyOrder RcloneCatalog.CHOICES.map { it.type } + "local"
    }
}
