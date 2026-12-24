import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PitestArgumentsTest {
    private fun arguments(
        packages: List<String> = listOf("dev.npn.core.index", "dev.npn.core.app"),
        threads: Int = 2,
        excludedTests: List<String> = emptyList(),
    ) = PitestArguments(
        targetPackages = packages,
        targetTests = listOf("dev.npn.core.*"),
        excludedTestClasses = excludedTests,
        excludedClasses = MutationTestTask.KotlinDefaults.EXCLUDED_CLASSES,
        excludedMethods = MutationTestTask.KotlinDefaults.EXCLUDED_METHODS,
        avoidCallsTo = MutationTestTask.KotlinDefaults.AVOID_CALLS_TO,
        mutators = listOf("DEFAULTS"),
        threads = threads,
        minionJvmArgs = listOf("-Xmx768m"),
    )

    private fun commandLine(arguments: PitestArguments) =
        arguments.toCommandLine(
            reportDir = File("/r"),
            classPathFile = File("/cp.txt"),
            mutableCodePaths = listOf(File("/main")),
            sourceDirs = listOf(File("/a"), File("/b")),
        )

    @Test
    fun eachPackageIsMutatedWithItsSubpackages() {
        val line = commandLine(arguments())
        assertTrue("--targetClasses=dev.npn.core.index.*,dev.npn.core.app.*" in line, line.toString())
        assertTrue("--sourceDirs=/a,/b" in line, line.toString())
        assertTrue("--classPathFile=/cp.txt" in line, line.toString())
        assertTrue("--threads=2" in line, line.toString())
    }

    @Test
    fun kotlinNullChecksAndGeneratedMembersAreLeftAlone() {
        val line = commandLine(arguments())
        assertTrue(line.any { it.startsWith("--avoidCallsTo=") && "kotlin.jvm.internal" in it }, line.toString())
        assertTrue(line.any { it.startsWith("--excludedMethods=") && "component*" in it }, line.toString())
    }

    @Test
    fun anEmptyListLeavesItsOptionOut() {
        val line = commandLine(arguments(excludedTests = emptyList()))
        assertFalse(line.any { it.startsWith("--excludedTestClasses") }, line.toString())
        assertEquals(1, line.count { it.startsWith("--targetTests=") })
    }

    @Test
    fun classGlobsReplaceThePackages() {
        val line =
            commandLine(
                arguments().copy(targetClassGlobs = listOf("dev.npn.core.index.Indexer*", "dev.npn.core.app.Session*")),
            )
        assertTrue("--targetClasses=dev.npn.core.index.Indexer*,dev.npn.core.app.Session*" in line, line.toString())
        assertFailsWith<IllegalArgumentException> { arguments().copy(targetClassGlobs = listOf("*")) }
        assertFailsWith<IllegalArgumentException> { arguments().copy(targetClassGlobs = listOf("Indexer*")) }
    }

    @Test
    fun aWholePackageAndANestedClassAreClassGlobsToo() {
        val globs = listOf("dev.npn.core.journal.*", "dev.npn.core.index.Indexer", "dev.npn.core.index.Indexer$*")
        assertEquals(globs, arguments().copy(targetClassGlobs = globs).targetClasses)
    }

    @Test
    fun aRefusedFilterSaysWhatToWrite() {
        val glob =
            assertFailsWith<IllegalArgumentException> { arguments().copy(targetClassGlobs = listOf("*.Indexer")) }
        assertTrue("dev.npn.core.index.*" in glob.message!!, glob.message)
        val name = assertFailsWith<IllegalArgumentException> { arguments(packages = listOf("dev.npn.core.journal.*")) }
        assertTrue("package alone" in name.message!!, name.message)
    }

    @Test
    fun onlyAShardMayFindNoMutants() {
        assertFalse(commandLine(arguments()).any { "failWhenNoMutations" in it })
        assertTrue("--failWhenNoMutations=false" in commandLine(arguments().copy(mayFindNoMutants = true)))
    }

    @Test
    fun aChangedMainSourceStandsForItsClasses() {
        val globs =
            ChangedClassGlobs.of(
                listOf(
                    "core/src/commonMain/kotlin/dev/npn/core/index/Indexer.kt",
                    "core/src/desktopMain/kotlin/dev/npn/core/fs/LocalFs.kt",
                    "core/src/jvmSharedMain/kotlin/dev/npn/core/pdf/Pages.kt",
                    // Tests, the Android target, other modules and non-Kotlin files are not mutated.
                    "core/src/desktopTest/kotlin/dev/npn/core/index/IndexerTest.kt",
                    "core/src/androidMain/kotlin/dev/npn/core/fs/SafFs.kt",
                    "composeApp/src/commonMain/kotlin/dev/npn/app/App.kt",
                    "core/schemas/x.json",
                ),
            )

        assertEquals(
            listOf("dev.npn.core.fs.LocalFs*", "dev.npn.core.index.Indexer*", "dev.npn.core.pdf.Pages*"),
            globs,
        )
    }

    @Test
    fun refusesWhatWouldMutateNothingOrEverything() {
        listOf(
            emptyList(),
            listOf("dev.npn.core.*"),
            listOf("dev.npn..core"),
            listOf(""),
        ).forEach { packages ->
            assertFailsWith<IllegalArgumentException>(packages.toString()) { arguments(packages = packages) }
        }
        assertFailsWith<IllegalArgumentException> { arguments(threads = 0) }
    }
}
