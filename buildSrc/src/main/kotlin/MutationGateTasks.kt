import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask

/** Puts the reports of a split run's shards, one directory each, back together ([ShardMerge]). */
@UntrackedTask(because = "It checks and joins a few files; there is nothing worth reusing.")
abstract class MergeMutationReportsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val shards: DirectoryProperty

    @get:OutputFile
    abstract val merged: RegularFileProperty

    @TaskAction
    fun merge() {
        val dirs =
            shards
                .get()
                .asFile
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory }
                .sorted()
        merged.get().asFile.writeText(ShardMerge.merge(dirs))
    }
}

/** Writes the job matrix of the reruns a comparison of two full runs needs ([MutationReruns]). */
@UntrackedTask(because = "It reads two reports; there is nothing worth reusing.")
abstract class PlanMutationRerunsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val baseline: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val current: RegularFileProperty

    @get:OutputFile
    abstract val plan: RegularFileProperty

    @TaskAction
    fun write() {
        val reruns =
            MutationReruns.plan(
                MutationReport.read(baseline.get().asFile),
                MutationReport.read(current.get().asFile),
            )
        plan.get().asFile.writeText(MutationReruns.toMatrix(reruns))
    }
}

/** Rewrites the committed table that balances the shards ([MutationCosts]) from a full run's report. */
@UntrackedTask(because = "Run by hand, to change a committed file.")
abstract class UpdateMutationCostsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val report: RegularFileProperty

    @get:OutputFile
    abstract val costs: RegularFileProperty

    @TaskAction
    fun update() {
        costs.get().asFile.writeText(MutationCosts.table(MutationReport.read(report.get().asFile)))
    }
}

/**
 * Compares a PIT run with the one it is measured against and fails when a score dropped
 * ([MutationComparison]). Given [reruns], only a drop they confirm fails. The report goes to the
 * quiet log level, so `-q` keeps just the report (mutation.yml puts it in the run's summary).
 */
@UntrackedTask(because = "It reads two reports and fails on a drop; it produces nothing to reuse.")
abstract class MutationScoreComparisonTask : DefaultTask() {
    /** The baseline's `mutations.xml`. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val baseline: RegularFileProperty

    /** This version's `mutations.xml`. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val current: RegularFileProperty

    /** The plan [PlanMutationRerunsTask] wrote; its reports are in [reruns]. */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val rerunPlan: RegularFileProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val reruns: DirectoryProperty

    @TaskAction
    fun compare() {
        val confirmed = rerunPlan.isPresent
        val plan = if (confirmed) MutationReruns.fromMatrix(rerunPlan.get().asFile.readText()) else emptyList()

        fun runs(
            side: Rerun.Side,
            report: RegularFileProperty,
        ): MutationRuns {
            val full = MutationReport.read(report.get().asFile)
            return MutationRuns(
                full,
                if (confirmed) MutationReruns.read(plan, side, full, reruns.get().asFile) else emptyList(),
            )
        }
        val comparison = MutationComparison(runs(Rerun.Side.BASELINE, baseline), runs(Rerun.Side.CURRENT, current))
        logger.quiet(comparison.report())
        checkReport(!comparison.comparesNothing) { "The two runs have no package in common: nothing compared" }
        checkReport(comparison.dropped.isEmpty()) {
            val drops = comparison.dropped.joinToString { "${it.name} ${it.baseline} → ${it.current}" }
            val advice =
                if (confirmed) {
                    "confirmed by reruns"
                } else {
                    "one run of each: run what differs again before trusting it (#144)"
                }
            "The mutation score dropped against the baseline ($advice): $drops"
        }
    }
}
