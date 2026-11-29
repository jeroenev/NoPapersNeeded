import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** The detected and all mutants of a class, a package or a run. */
data class MutantCounts(
    val detected: Int,
    val total: Int,
) {
    val survivors: Int get() = total - detected

    operator fun plus(other: MutantCounts) = MutantCounts(detected + other.detected, total + other.total)

    /** Whether this score is lower than [other]'s, compared as exact fractions. */
    fun isBelow(other: MutantCounts): Boolean = detected.toLong() * other.total < other.detected.toLong() * total

    override fun toString(): String =
        if (total == 0) "-" else "%.1f%% (%d/%d)".format(Locale.ROOT, PERCENT * detected / total, detected, total)

    private companion object {
        const val PERCENT = 100.0
    }
}

/**
 * A PIT run's mutants per mutated class (nested classes counted with their outer class), read
 * from its `mutations.xml`. A mutant is detected when PIT says so: killed, timed out or crashed.
 */
class MutationScores(
    val byClass: Map<String, MutantCounts>,
) {
    val byPackage: Map<String, MutantCounts> =
        byClass.entries
            .groupBy({ it.key.substringBeforeLast('.', "") }, { it.value })
            .mapValues { (_, counts) -> counts.reduce(MutantCounts::plus) }

    companion object {
        fun read(file: File): MutationScores {
            val factory =
                DocumentBuilderFactory.newInstance().apply {
                    setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }
            val mutations = factory.newDocumentBuilder().parse(file).getElementsByTagName("mutation")
            val counts = HashMap<String, MutantCounts>()
            for (index in 0 until mutations.length) {
                val mutation = mutations.item(index) as Element
                val mutatedClass =
                    mutation
                        .getElementsByTagName("mutatedClass")
                        .item(0)
                        .textContent
                        .trim()
                        .substringBefore('$')
                val detected = if (mutation.getAttribute("detected").toBoolean()) 1 else 0
                counts.merge(mutatedClass, MutantCounts(detected, 1), MutantCounts::plus)
            }
            return MutationScores(counts)
        }
    }
}

/**
 * A run against an earlier one (the baseline), over the packages both mutated: a package's score,
 * or the score of all of them together, may not drop. Classes that gained survivors are listed too,
 * since PIT's numbers are per run and a total can hide a class getting worse.
 */
class MutationComparison(
    baseline: MutationScores,
    current: MutationScores,
) {
    data class Row(
        val name: String,
        val baseline: MutantCounts?,
        val current: MutantCounts?,
    ) {
        val compared: Boolean get() = baseline != null && current != null
        val dropped: Boolean get() = baseline != null && current != null && current.isBelow(baseline)
    }

    val packages: List<Row> =
        (baseline.byPackage.keys + current.byPackage.keys)
            .sorted()
            .map { Row(it, baseline.byPackage[it], current.byPackage[it]) }

    /** All the packages both runs mutated, together. */
    val overall: Row =
        packages.filter { it.compared }.let { rows ->
            Row(
                "All compared packages",
                rows.mapNotNull { it.baseline }.fold(MutantCounts(0, 0), MutantCounts::plus),
                rows.mapNotNull { it.current }.fold(MutantCounts(0, 0), MutantCounts::plus),
            )
        }

    val dropped: List<Row> = (packages + overall).filter { it.dropped }

    /** Classes both runs mutated whose survivors went up, the largest increase first. */
    val moreSurvivors: List<Triple<String, Int, Int>> =
        baseline.byClass.keys
            .intersect(current.byClass.keys)
            .map { Triple(it, baseline.byClass.getValue(it).survivors, current.byClass.getValue(it).survivors) }
            .filter { (_, before, after) -> after > before }
            .sortedByDescending { (_, before, after) -> after - before }

    fun report(): String =
        buildString {
            appendLine("### Mutation score against the baseline")
            appendLine()
            appendLine("| Package | Baseline | This run | |")
            appendLine("|---|---|---|---|")
            for (row in packages + overall) {
                val note =
                    when {
                        row.dropped -> "**dropped**"
                        !row.compared -> "not in both runs"
                        else -> ""
                    }
                appendLine("| ${row.name} | ${row.baseline ?: "-"} | ${row.current ?: "-"} | $note |")
            }
            if (moreSurvivors.isNotEmpty()) {
                appendLine()
                appendLine("Classes with more surviving mutants than the baseline:")
                appendLine()
                moreSurvivors.forEach { (name, before, after) -> appendLine("- `$name`: $before → $after") }
            }
        }
}
