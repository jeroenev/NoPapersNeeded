import java.io.File
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AotCacheTest {
    private val root: File = createTempDirectory("aot-cache").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun launcherGetsTheCacheOptionsInItsJavaOptions() {
        val cfg = "[Application]\napp.mainclass=A\n\n[JavaOptions]\njava-options=-Da=b\n\n[ArgOptions]\narguments=x\n"

        assertEquals(
            "[Application]\napp.mainclass=A\n\n[JavaOptions]\n" +
                "java-options=-XX:AOTCache=\$APPDIR/app.aot\n" +
                "java-options=-Xlog:aot*=off\njava-options=-Xlog:cds*=off\n" +
                "java-options=-Da=b\n\n[ArgOptions]\narguments=x\n",
            AotCache.launcherConfig(cfg),
        )
    }

    @Test
    fun launcherConfigurationWithoutJavaOptionsIsRefused() {
        assertFailsWith<IllegalArgumentException> { AotCache.launcherConfig("[Application]\n") }
    }

    @Test
    fun onlyTheJarsGetTheFixedTime() {
        val jar = root.resolve("a.jar").apply { writeText("jar") }
        val cfg = root.resolve("a.cfg").apply { writeText("cfg") }

        AotCache.stampJars(root, Instant.EPOCH)

        assertEquals(0, jar.lastModified())
        assertEquals(true, cfg.lastModified() > 0)
    }

    @Test
    fun windowsTimeFitsACabinetThatCountsInStepsOfTwoSeconds() {
        assertEquals(0, AotCache.jarTime(windows = true).epochSecond % 2)
    }

    @Test
    fun optionWithASpaceStaysOneOption() {
        assertEquals("\"-Da=b c\" \"-Dd=e\"", AotCache.toolOptions(listOf("-Da=b c", "-Dd=e")))
    }
}
