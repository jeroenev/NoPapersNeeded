import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import kotlin.math.ceil

/**
 * One job of the confirmation: some methods of one version, mutated once more. PIT picks classes and
 * leaves out methods by name, so a job is its compiled classes and the names it does not want there.
 */
data class Rerun(
    val side: Side,
    val round: Int,
    val part: Int,
    val classes: List<String>,
    val excludedMethods: List<String>,
) {
    enum class Side(
        val id: String,
    ) {
        BASELINE("baseline"),
        CURRENT("current"),
    }

    val name: String get() = "${side.id}-$round-$part"

    /** The mutants of [full], this version's full run, that the job runs again. */
    fun mutantsOf(full: MutationReport): List<Mutant> =
        full.mutants.filter { it.id.site.mutatedClass in classes && it.id.site.method !in excludedMethods }
}

/**
 * The reruns that settle a comparison: every method whose two full runs differ, [ROUNDS] times on
 * each version. A mutant counts as lost only when all four runs of the baseline detect it and none
 * of this version's do; one that a test kills by chance does that at most once in 256 comparisons.
 *
 * Whole classes would cost more than the full runs do: chance picks a few dozen mutants a run, and
 * most of them are in the dearest classes.
 *
 * Written as a GitHub job matrix, one job per [Rerun], and read back to check that all of them ran.
 */
object MutationReruns {
    const val ROUNDS = 3

    /** Seconds of one test process: about 25 minutes of a job, which runs two. */
    private const val MAX_COST_PER_JOB = 3000.0

    fun plan(
        baseline: MutationReport,
        current: MutationReport,
    ): List<Rerun> {
        val differing = MutationComparison(MutationRuns(baseline), MutationRuns(current)).differingMethods
        return listOf(Rerun.Side.BASELINE to baseline, Rerun.Side.CURRENT to current).flatMap { (side, report) ->
            // A method only one version has reruns on that version alone.
            val mutants = report.mutants.filter { it.id.site.mutatedMethod in differing }
            val costs = mutants.groupBy { it.id.site.mutatedClass }.mapValues { MutationCosts.of(it.value) }
            val parts = ceil(costs.values.sum() / MAX_COST_PER_JOB).toInt().coerceIn(1, costs.size.coerceAtLeast(1))
            val split = BalancedSplit.of(costs, parts).filter { it.isNotEmpty() }
            (1..ROUNDS).flatMap { round ->
                split.mapIndexed {
                    index,
                    classes,
                    ->
                    Rerun(side, round, index + 1, classes, unwanted(classes, report, differing))
                }
            }
        }
    }

    private fun unwanted(
        classes: List<String>,
        report: MutationReport,
        differing: Set<MutatedMethod>,
    ): List<String> {
        val methods = report.mutants.map { it.id.site.mutatedMethod }.filter { it.mutatedClass in classes }
        val wanted = methods.filter { it in differing }.mapTo(HashSet()) { it.name }
        return methods
            .map { it.name }
            .filter { it !in wanted }
            .distinct()
            .sorted()
    }

    fun toMatrix(reruns: List<Rerun>): String =
        JsonOutput.toJson(
            mapOf(
                "include" to
                    reruns.map {
                        mapOf(
                            "name" to it.name,
                            "side" to it.side.id,
                            "round" to it.round,
                            "part" to it.part,
                            "classes" to it.classes.joinToString(","),
                            "excludedMethods" to it.excludedMethods.joinToString(","),
                        )
                    },
            ),
        )

    fun fromMatrix(json: String): List<Rerun> {
        val include = (JsonSlurper().parseText(json) as? Map<*, *>)?.get("include") as? List<*>
        return include.orEmpty().map { entry ->
            entry as Map<*, *>
            Rerun(
                side = Rerun.Side.entries.single { it.id == entry["side"] },
                round = entry["round"] as Int,
                part = entry["part"] as Int,
                classes = names(entry["classes"]),
                excludedMethods = names(entry["excludedMethods"]),
            )
        }
    }

    private fun names(list: Any?) = (list as String).split(',').filter { it.isNotEmpty() }

    /**
     * The reports of [side]'s [reruns] in [dir], as `<name>.xml`. A missing one fails, and so does
     * one without exactly the mutants of [full] it was to run.
     */
    fun read(
        reruns: List<Rerun>,
        side: Rerun.Side,
        full: MutationReport,
        dir: File,
    ): List<MutationReport> =
        reruns.filter { it.side == side }.map { rerun ->
            val report = MutationReport.read(File(dir, "${rerun.name}.xml"))
            checkReport(report.mutants.mapTo(HashSet()) { it.id } == rerun.mutantsOf(full).mapTo(HashSet()) { it.id }) {
                "Rerun ${rerun.name} did not run exactly the mutants it was given"
            }
            report
        }
}
