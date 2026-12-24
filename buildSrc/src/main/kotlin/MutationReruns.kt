import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import java.io.File
import kotlin.math.ceil

/** One job of the confirmation: some classes of one version, mutated once more. */
data class Rerun(
    val side: Side,
    val round: Int,
    val part: Int,
    val classes: List<String>,
) {
    enum class Side(
        val id: String,
    ) {
        BASELINE("baseline"),
        CURRENT("current"),
    }

    val name: String get() = "${side.id}-$round-$part"
}

/**
 * The reruns that settle a comparison: every class whose two full runs differ, [ROUNDS] times on
 * each version. A mutant counts as lost only when all four runs of the baseline detect it and none
 * of this version's do; one that a test kills by chance does that at most once in 256 comparisons.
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
        val differing = MutationComparison(MutationRuns(baseline), MutationRuns(current)).differingClasses
        return listOf(Rerun.Side.BASELINE to baseline, Rerun.Side.CURRENT to current).flatMap { (side, report) ->
            // A class only one version has reruns on that version alone.
            val costs = report.byOuterClass.filterKeys { it in differing }.mapValues { MutationCosts.of(it.value) }
            val parts = ceil(costs.values.sum() / MAX_COST_PER_JOB).toInt().coerceIn(1, costs.size.coerceAtLeast(1))
            val split = BalancedSplit.of(costs, parts).filter { it.isNotEmpty() }
            (1..ROUNDS).flatMap { round ->
                split.mapIndexed { index, classes -> Rerun(side, round, index + 1, classes) }
            }
        }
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
                            "classes" to MutableClasses.globs(it.classes).joinToString(","),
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
                classes = (entry["classes"] as String).split(',').map(::outerClassOf).distinct(),
            )
        }
    }

    /** The reports of [reruns] in [dir], as `<name>.xml`, per version; one missing or partial fails. */
    fun read(
        reruns: List<Rerun>,
        dir: File,
    ): Map<Rerun.Side, List<MutationReport>> =
        reruns.groupBy({ it.side }) { rerun ->
            val report = MutationReport.read(File(dir, "${rerun.name}.xml"))
            if (report.byOuterClass.keys != rerun.classes.toSet()) {
                throw GradleException("Rerun ${rerun.name} did not mutate exactly the classes it was given")
            }
            report
        }
}
