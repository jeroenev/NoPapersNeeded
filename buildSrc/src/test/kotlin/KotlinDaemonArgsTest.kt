import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * buildSrc is a build of its own and does not read the root gradle.properties, so its own file
 * repeats the Kotlin daemon's line. The two must agree: whichever build starts the Kotlin daemon
 * sets its heap for every later compile, since a daemon with more memory than asked for is reused.
 */
class KotlinDaemonArgsTest {
    // The test task runs in buildSrc/.
    private fun kotlinDaemonArgs(path: String): String? {
        val properties = Properties()
        File(path).reader().use(properties::load)
        return properties.getProperty("kotlin.daemon.jvmargs")
    }

    @Test
    fun buildSrcStartsTheKotlinDaemonTheRootBuildAsksFor() {
        assertEquals(kotlinDaemonArgs("../gradle.properties"), kotlinDaemonArgs("gradle.properties"))
    }
}
