import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MutationScoresTest {
    private val dir = createTempDirectory("mutation-scores").toFile().apply { deleteOnExit() }

    /** A mutations.xml as PIT writes it, one mutation per (class, detected) pair. */
    private fun report(
        name: String,
        vararg mutants: Pair<String, Boolean>,
    ): File =
        File(dir, name).apply {
            writeText(
                buildString {
                    appendLine("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    appendLine("<mutations partial=\"true\">")
                    for ((mutatedClass, detected) in mutants) {
                        val status = if (detected) "KILLED" else "SURVIVED"
                        append("<mutation detected='$detected' status='$status' numberOfTestsRun='3'>")
                        append("<sourceFile>X.kt</sourceFile><mutatedClass>$mutatedClass</mutatedClass>")
                        appendLine("<mutatedMethod>m</mutatedMethod><lineNumber>1</lineNumber></mutation>")
                    }
                    appendLine("</mutations>")
                },
            )
        }

    private fun mutants(
        mutatedClass: String,
        detected: Int,
        survived: Int,
    ) = List(detected) { mutatedClass to true } + List(survived) { mutatedClass to false }

    @Test
    fun countsMutantsPerClassAndPackageWithNestedClassesInTheirOuterClass() {
        val scores =
            MutationScores.read(
                report(
                    "a.xml",
                    "dev.npn.core.index.Indexer" to true,
                    "dev.npn.core.index.Indexer\$Batch" to false,
                    "dev.npn.core.app.Session" to true,
                ),
            )

        assertEquals(MutantCounts(1, 2), scores.byClass["dev.npn.core.index.Indexer"])
        assertEquals(MutantCounts(1, 2), scores.byPackage["dev.npn.core.index"])
        assertEquals(MutantCounts(1, 1), scores.byPackage["dev.npn.core.app"])
    }

    @Test
    fun aLowerScoreInAComparedPackageIsADrop() {
        val baseline = report("b.xml", *mutants("p.A", 8, 2).toTypedArray(), *mutants("q.B", 5, 5).toTypedArray())
        val current = report("c.xml", *mutants("p.A", 7, 3).toTypedArray(), *mutants("q.B", 6, 4).toTypedArray())

        val comparison = MutationComparison(MutationScores.read(baseline), MutationScores.read(current))

        assertEquals(listOf("p"), comparison.dropped.map { it.name })
        assertEquals(listOf(Triple("p.A", 2, 3)), comparison.moreSurvivors)
        assertTrue("**dropped**" in comparison.report(), comparison.report())
    }

    @Test
    fun theSameScoreOverMoreMutantsIsNoDrop() {
        val baseline = report("b2.xml", *mutants("p.A", 3, 1).toTypedArray())
        val current = report("c2.xml", *mutants("p.A", 6, 2).toTypedArray())

        val comparison = MutationComparison(MutationScores.read(baseline), MutationScores.read(current))

        assertTrue(comparison.dropped.isEmpty(), comparison.report())
    }

    @Test
    fun aPackageOnlyOneRunMutatedIsNotCompared() {
        val baseline = report("b3.xml", *mutants("p.A", 3, 1).toTypedArray(), *mutants("old.C", 9, 0).toTypedArray())
        val current = report("c3.xml", *mutants("p.A", 3, 1).toTypedArray(), *mutants("new.D", 0, 4).toTypedArray())

        val comparison = MutationComparison(MutationScores.read(baseline), MutationScores.read(current))

        assertTrue(comparison.dropped.isEmpty(), comparison.report())
        assertFalse(comparison.packages.single { it.name == "new" }.compared)
        assertEquals(MutantCounts(3, 4), comparison.overall.current)
    }
}
