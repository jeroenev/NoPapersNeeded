import org.gradle.api.GradleException
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MutationShardsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val costs = mapOf("p.Big" to 100.0, "p.B" to 40.0, "p.C" to 35.0, "q.D" to 30.0, "q.E" to 0.0)

    /** A shard's directory, its report one killed mutant per class it has. */
    private fun shard(
        number: Int,
        count: Int = 3,
        costs: Map<String, Double> = this.costs,
        mutated: (ShardManifest) -> List<String> = { it.classes },
        name: String = "shard-$number",
    ): File {
        val manifest = ShardManifest.of(Shard(number, count), costs)
        val dir = File(temp.root, name)
        mutationReport(File(dir, ShardMerge.REPORT), mutated(manifest).flatMap { mutants(it, "KS") })
        manifest.write(File(dir, ShardManifest.FILE))
        return dir
    }

    @Test
    fun everyClassIsInExactlyOneShardAndTheShardsAreEven() {
        val shards = (1..3).map { ShardManifest.of(Shard(it, 3), costs) }

        assertEquals(costs.keys.sorted(), shards.flatMap { it.classes }.sorted())
        assertEquals(listOf("p.Big"), shards.first().classes)
        val totals = shards.map { shard -> shard.classes.sumOf { costs.getValue(it) } }
        assertEquals(listOf(100.0, 40.0, 65.0), totals)
        // The order the classes were found in differs between machines and must not matter.
        val reversed = costs.entries.reversed().associate { it.key to it.value }
        assertEquals(shards[1], ShardManifest.of(Shard(2, 3), reversed))
    }

    @Test
    fun theManifestSurvivesItsFile() {
        val manifest = ShardManifest.of(Shard(2, 3), costs)
        val file = temp.newFile()
        manifest.write(file)
        assertEquals(manifest, ShardManifest.read(file))
    }

    @Test
    fun theShardsMergeIntoOneReportWithEveryMutantOnce() {
        val merged = temp.newFile().apply { writeText(ShardMerge.merge(listOf(shard(3), shard(1), shard(2)))) }

        val report = MutationReport.read(merged)
        assertEquals(costs.keys, report.byOuterClass.keys)
        assertEquals(2 * costs.size, report.mutants.size)
    }

    /** A run over a few classes has one shard, which the workflow's download puts in the directory itself. */
    @Test
    fun aSingleShardIsFoundWithoutADirectoryOfItsOwn() {
        val only = shard(1, count = 1)
        File(only, "p").mkdirs() // PIT's HTML report of a package

        assertEquals(listOf(only), ShardMerge.shardsIn(only))
        val merged = temp.newFile().apply { writeText(ShardMerge.merge(ShardMerge.shardsIn(only))) }
        assertEquals(2 * costs.size, MutationReport.read(merged).mutants.size)
    }

    @Test
    fun severalShardsAreFoundInDirectoriesOfTheirOwn() {
        val dirs = (1..3).map { shard(it) }

        assertEquals(dirs, ShardMerge.shardsIn(temp.root))
    }

    @Test
    fun aShardWithoutMutantsIsStillAShard() {
        val merged = temp.newFile().apply { writeText(ShardMerge.merge((1..6).map { shard(it, 6) })) }
        assertEquals(2 * costs.size, MutationReport.read(merged).mutants.size)
        assertTrue(ShardManifest.of(Shard(6, 6), costs).classes.isEmpty())
    }

    @Test
    fun anythingShortOfTheWholeRunFails() {
        fun failure(vararg dirs: File) = assertFailsWith<GradleException> { ShardMerge.merge(dirs.toList()) }.message!!

        assertTrue("shard 2" in failure(shard(1), shard(3)))
        assertTrue("twice" in failure(shard(1), shard(2), shard(3), shard(3, name = "again")))
        assertTrue("not its own" in failure(shard(1), shard(2, mutated = { listOf("p.Big") }), shard(3)))
        assertTrue("differently" in failure(shard(1), shard(2, costs = costs + ("q.F" to 1.0)), shard(3)))
        assertTrue("mutated anything" in failure(shard(1, count = 1, mutated = { emptyList() })))
        failure()
    }

    @Test
    fun aShardWhoseReportWasCutShortOrIsMissingFails() {
        val dirs = listOf(shard(1), shard(2), shard(3))
        val report = File(dirs[1], ShardMerge.REPORT)
        report.writeText(report.readText().substringBefore("</mutations>"))
        assertFailsWith<GradleException> { ShardMerge.merge(dirs) }
        report.delete()
        assertFailsWith<GradleException> { ShardMerge.merge(dirs) }
    }

    @Test
    fun aClassTheTableDoesNotKnowIsPricedByItsSize() {
        val estimated =
            MutationCosts.estimate(
                mapOf("a" to 100L, "b" to 300L, "new" to 200L),
                mapOf(
                    "a" to 10.0,
                    "b" to 30.0,
                ),
            )
        assertEquals(mapOf("a" to 10.0, "b" to 30.0, "new" to 20.0), estimated)
        assertEquals(mapOf("a" to 5.0), MutationCosts.estimate(mapOf("a" to 5L), emptyMap()))
    }

    @Test
    fun theCostTableReadsBackWhatAReportCost() {
        val report = mutationReport(temp.newFile(), mutants("p.A", "KSTN") + mutants("p.B\$x", "N"))
        assertEquals(mapOf("p.A" to 10.0, "p.B" to 0.0), MutationCosts.parse(MutationCosts.table(report)))
    }

    @Test
    fun theClassesToMutateComeFromTheCompiledOnes() {
        val root = temp.newFolder()
        listOf("p/A.class", "p/A\$b\$1.class", "p/sub/C.class", "p/Db_Impl.class", "pq/D.class", "p/A.txt").forEach {
            File(root, it).apply { parentFile.mkdirs() }.writeText("12345")
        }

        val excluded = MutationTestTask.KotlinDefaults.EXCLUDED_CLASSES
        assertEquals(mapOf("p.A" to 10L, "p.sub.C" to 5L), MutableClasses.find(listOf(root), listOf("p.*"), excluded))
        assertEquals(mapOf("p.A" to 10L), MutableClasses.find(listOf(root), listOf("p.A*"), excluded))
        assertEquals(listOf("p.A", "p.A$*"), MutableClasses.globs(listOf("p.A")))
    }

    @Test
    fun aShardIsWrittenAsItsNumberOfHowMany() {
        assertEquals(Shard(2, 6), Shard.parse("2/6"))
        listOf("", "2", "0/6", "7/6", "a/b", "1/2/3").forEach {
            assertFailsWith<IllegalArgumentException>(it) { Shard.parse(it) }
        }
    }
}
