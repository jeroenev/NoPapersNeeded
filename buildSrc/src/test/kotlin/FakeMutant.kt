import java.io.File

/** A mutant as PIT writes it: `K`illed, `T`imed out, `S`urvived or `N`o coverage. */
data class FakeMutant(
    val mutatedClass: String,
    val outcome: Char,
    val index: Int = 0,
    val method: String = "m",
    val line: Int = 1,
    val tests: Int = 3,
)

/** One mutant per letter of [outcomes], in one method, in bytecode order. */
fun mutants(
    mutatedClass: String,
    outcomes: String,
    method: String = "m",
    firstLine: Int = 1,
) = outcomes.mapIndexed { index, outcome -> FakeMutant(mutatedClass, outcome, index, method, firstLine + index) }

fun mutationsXml(mutants: List<FakeMutant>): String =
    buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
        appendLine("<mutations partial=\"true\">")
        for (mutant in mutants) {
            val status =
                when (mutant.outcome) {
                    'K' -> "KILLED"
                    'T' -> "TIMED_OUT"
                    'S' -> "SURVIVED"
                    'N' -> "NO_COVERAGE"
                    else -> error("No outcome ${mutant.outcome}")
                }
            append("<mutation detected='${mutant.outcome in "KT"}' status='$status' ")
            append("numberOfTestsRun='${if (mutant.outcome in "NT") 0 else mutant.tests}'>")
            append("<sourceFile>X.kt</sourceFile><mutatedClass>${mutant.mutatedClass}</mutatedClass>")
            append("<mutatedMethod>${mutant.method}</mutatedMethod><methodDescription>()V</methodDescription>")
            append("<lineNumber>${mutant.line}</lineNumber><mutator>org.pitest.VoidMethodCallMutator</mutator>")
            append("<indexes><index>${mutant.index}</index></indexes><blocks><block>0</block></blocks>")
            appendLine("<killingTest/><description>removed call</description></mutation>")
        }
        appendLine("</mutations>")
    }

fun mutationReport(
    file: File,
    mutants: List<FakeMutant>,
): MutationReport {
    file.parentFile.mkdirs()
    file.writeText(mutationsXml(mutants))
    return MutationReport.read(file)
}
