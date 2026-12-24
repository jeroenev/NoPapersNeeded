import org.gradle.api.GradleException
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MutationComparisonTest {
    @get:Rule
    val temp = TemporaryFolder()

    private var files = 0

    private fun report(mutants: List<FakeMutant>) = mutationReport(File(temp.root, "${files++}.xml"), mutants)

    /** One class with the outcomes of its full run, then of each rerun. */
    private fun runs(
        vararg outcomes: String,
        mutatedClass: String = "p.A",
    ) = outcomes.map { report(mutants(mutatedClass, it)) }.let { MutationRuns(it.first(), it.drop(1)) }

    private fun compare(
        baseline: List<FakeMutant>,
        current: List<FakeMutant>,
    ) = MutationComparison(MutationRuns(report(baseline)), MutationRuns(report(current)))

    @Test
    fun aLowerScoreInAComparedPackageIsADropAndNamesTheMutant() {
        val comparison =
            compare(mutants("p.A", "KKS") + mutants("q.B", "KSS"), mutants("p.A", "KSS") + mutants("q.B", "KKS"))

        assertEquals(listOf("p"), comparison.dropped.map { it.name })
        assertEquals(listOf("`p.A.m`, line 2: removed call: killed → not detected"), comparison.lost)
        assertEquals(1, comparison.gained.size)
        assertEquals(setOf(MutatedMethod("p.A", "m"), MutatedMethod("q.B", "m")), comparison.differingMethods)
        assertTrue("**dropped**" in comparison.report(), comparison.report())
        assertTrue(comparison.lost.single() in comparison.report(), comparison.report())
    }

    @Test
    fun aDropTheRerunsConfirmIsADrop() {
        val comparison = MutationComparison(runs("KK", "KK", "KK", "KK"), runs("KS", "KS", "KS", "KS"))
        assertEquals(listOf("p", "All compared packages"), comparison.dropped.map { it.name })
        assertEquals(1, comparison.lost.size)
    }

    @Test
    fun aMutantWhoseRunsDisagreeCountsTheSameForBothAndIsNamed() {
        listOf(
            runs("KK", "KS", "KK", "KK") to runs("KS", "KS", "KS", "KS"),
            runs("KK", "KK", "KK", "KK") to runs("KS", "KS", "KK", "KS"),
        ).forEach { (baseline, current) ->
            val comparison = MutationComparison(baseline, current)
            assertTrue(comparison.dropped.isEmpty(), comparison.report())
            assertEquals(1, comparison.unsettled.size, comparison.report())
            assertEquals(MutantCounts(1, 2), comparison.overall.baseline)
            assertEquals(MutantCounts(1, 2), comparison.overall.current)
        }
    }

    @Test
    fun aTimeoutUnderLoadNeitherAddsToTheBaselineNorHidesALostKill() {
        val busyBaseline = MutationComparison(runs("T", "S", "S", "S"), runs("S", "S", "S", "S"))
        assertTrue(busyBaseline.dropped.isEmpty(), busyBaseline.report())

        val busyBranch = MutationComparison(runs("K", "K", "K", "K"), runs("T", "S", "S", "S"))
        assertEquals(1, busyBranch.lost.size, busyBranch.report())
        assertTrue(busyBranch.dropped.isNotEmpty())

        val hangs = MutationComparison(runs("T", "T", "T", "T"), runs("S", "S", "S", "S"))
        assertEquals(1, hangs.lost.size, hangs.report())

        val killedThenHangs = MutationComparison(runs("K", "K", "K", "K"), runs("T", "T", "T", "T"))
        assertTrue(killedThenHangs.dropped.isEmpty(), killedThenHangs.report())
        // Yet the first runs differ, so it is run again.
        assertEquals(setOf(MutatedMethod("p.A", "m")), killedThenHangs.differingMethods)
    }

    @Test
    fun movedLinesAreTheSameMutants() {
        val comparison = compare(mutants("p.A", "KSK"), mutants("p.A", "KSK", firstLine = 40))
        assertTrue(comparison.differingMethods.isEmpty(), comparison.report())
        assertTrue(comparison.missedInChangedCode.isEmpty(), comparison.report())
    }

    @Test
    fun aMethodWithMoreMutantsIsChangedCodeAndCountsTowardsTheScore() {
        val comparison =
            compare(
                mutants("p.A", "KK") + mutants("p.A", "K", "n"),
                mutants("p.A", "KKSS") + mutants("p.A", "K", "n"),
            )

        assertTrue(comparison.lost.isEmpty())
        assertEquals(2, comparison.missedInChangedCode.size)
        assertEquals(MutantCounts(3, 3), comparison.overall.baseline)
        assertEquals(MutantCounts(3, 5), comparison.overall.current)
        assertTrue(comparison.dropped.isNotEmpty())
    }

    @Test
    fun theSameScoreOverMoreMutantsIsNoDrop() {
        val comparison = compare(mutants("p.A", "KKKS"), mutants("p.A", "KKKKKKSS"))
        assertTrue(comparison.dropped.isEmpty(), comparison.report())
    }

    @Test
    fun aPackageOnlyOneRunMutatedIsNotCompared() {
        val comparison =
            compare(
                mutants("p.A", "KS") + mutants("old.C", "KKK"),
                mutants("p.A", "KS") + mutants("new.D", "SSS"),
            )

        assertTrue(comparison.dropped.isEmpty(), comparison.report())
        assertFalse(comparison.packages.single { it.name == "new" }.compared)
        assertTrue(comparison.differingMethods.isEmpty())
        assertFalse(comparison.comparesNothing)
        assertTrue(compare(mutants("old.C", "K"), mutants("new.D", "K")).comparesNothing)
    }

    @Test
    fun nestedClassesCountWithTheirOuterClass() {
        val comparison =
            compare(
                mutants("p.A", "K") + mutants("p.A\$b\$1", "K"),
                mutants("p.A", "K") + mutants("p.A\$b\$1", "S"),
            )
        assertEquals(setOf(MutatedMethod("p.A\$b\$1", "m")), comparison.differingMethods)
        assertEquals(MutantCounts(1, 2), comparison.packages.single().current)
    }

    @Test
    fun aRerunOfOtherCodeIsRefused() {
        assertFailsWith<GradleException> { runs("KS", "KSS") }
    }

    @Test
    fun theRerunsCoverEveryDifferingMethodOnBothVersionsAndLittleElse() {
        val same = mutants("p.A", "KS", "same") + mutants("p.Same", "KS")
        val baseline = report(same + mutants("p.A", "KK") + mutants("p.Gone", "K"))
        val current = report(same + mutants("p.A", "KT") + mutants("p.New\$x", "S"))

        val plan = MutationReruns.plan(baseline, current)

        assertEquals(2 * MutationReruns.ROUNDS, plan.size)
        plan.forEach { rerun ->
            val own = if (rerun.side == Rerun.Side.BASELINE) "p.Gone" else "p.New\$x"
            assertEquals(listOf("p.A", own), rerun.classes)
            assertEquals(listOf("same"), rerun.excludedMethods)
        }
        assertEquals(3, plan.first().mutantsOf(baseline).size)
        assertEquals(plan, MutationReruns.fromMatrix(MutationReruns.toMatrix(plan)))
        assertEquals(emptyList(), MutationReruns.plan(baseline, baseline))
        assertEquals("""{"include":[]}""", MutationReruns.toMatrix(emptyList()))
    }

    @Test
    fun manyDifferingClassesAreSplitOverJobs() {
        fun version(outcome: Char) =
            report((1..8).flatMap { c -> List(100) { FakeMutant("p.C$c", outcome, it, tests = 200) } })

        val plan = MutationReruns.plan(version('K'), version('S'))

        val round = plan.filter { it.side == Rerun.Side.CURRENT && it.round == 1 }
        assertTrue(round.size > 1, round.toString())
        assertEquals((1..8).map { "p.C$it" }, round.flatMap { it.classes }.sorted())
        assertEquals(plan.size, plan.map { it.name }.toSet().size)
    }

    @Test
    fun aMissingOrPartialRerunFails() {
        val dir = temp.newFolder()
        val full = report(mutants("p.A", "KS") + mutants("p.A", "K", "other") + mutants("p.B", "K"))
        val reruns = listOf(Rerun(Rerun.Side.CURRENT, 1, 1, listOf("p.A"), listOf("other")))

        fun read() = MutationReruns.read(reruns, Rerun.Side.CURRENT, full, dir)
        assertFailsWith<GradleException> { read() }

        val file = File(dir, "current-1-1.xml")
        mutationReport(file, mutants("p.A", "K"))
        assertFailsWith<GradleException> { read() }

        mutationReport(file, mutants("p.A", "KS") + mutants("p.B", "K"))
        assertFailsWith<GradleException> { read() }

        mutationReport(file, mutants("p.A", "SS"))
        assertEquals(1, read().size)
    }
}
