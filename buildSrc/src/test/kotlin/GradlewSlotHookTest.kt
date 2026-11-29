import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GradlewSlotHookTest {
    // The test task runs in buildSrc/.
    private val root = File("..")

    @Test
    fun theCommittedGradlewHoldsABuildSlot() {
        val gradlew = File(root, "gradlew").readText()
        assertTrue(
            GradlewSlotHook.isIn(gradlew),
            "gradlew lacks the build slot hook; regenerate it with ./gradlew wrapper, which adds it",
        )
        assertTrue(File(root, "gradle/build-slot.sh").canExecute(), "gradle/build-slot.sh must be executable")
    }

    @Test
    fun theHookGoesRightAfterTheShebangOnce() {
        val generated = "#!/bin/sh\n\n# the generated script\nexec java\n"
        val hooked = GradlewSlotHook.addTo(generated)

        assertEquals("#!/bin/sh\n\n" + GradlewSlotHook.lines + "\n# the generated script\nexec java\n", hooked)
        assertEquals(hooked, GradlewSlotHook.addTo(hooked))
    }

    @Test
    fun aScriptWithoutAShebangIsRefused() {
        assertFailsWith<IllegalArgumentException> { GradlewSlotHook.addTo("exec java\n") }
    }
}
