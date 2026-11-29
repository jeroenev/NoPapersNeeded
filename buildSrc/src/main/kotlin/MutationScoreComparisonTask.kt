import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask

/**
 * Compares a PIT run's `mutations.xml` with an earlier run's and fails when the mutation score of
 * a package both runs mutated, or of all of them together, dropped ([MutationComparison]). The
 * report goes to the quiet log level, so `-q` keeps just the report (mutation.yml puts it in the
 * run's summary).
 */
@UntrackedTask(because = "It reads two reports and fails on a drop; it produces nothing to reuse.")
abstract class MutationScoreComparisonTask : DefaultTask() {
    /** The earlier run's `mutations.xml`. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val baseline: RegularFileProperty

    /** This run's `mutations.xml`. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val current: RegularFileProperty

    @TaskAction
    fun compare() {
        val comparison =
            MutationComparison(
                MutationScores.read(baseline.get().asFile),
                MutationScores.read(current.get().asFile),
            )
        logger.quiet(comparison.report())
        if (comparison.dropped.isNotEmpty()) {
            throw GradleException(
                "The mutation score dropped against the baseline: " +
                    comparison.dropped.joinToString { "${it.name} ${it.baseline} → ${it.current}" },
            )
        }
    }
}
