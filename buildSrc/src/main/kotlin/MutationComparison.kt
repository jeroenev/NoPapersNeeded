import org.gradle.api.GradleException

/**
 * What every run of one version together says about a mutant. One run is not enough: a mutant can
 * time out because the machine was busy, or be killed only when a test's coroutines happen to
 * interleave a certain way (#144).
 */
enum class Verdict(
    val label: String,
) {
    /** Every run detected it, at least one with a failing test. */
    KILLED("killed"),

    /** Every run timed out on it. */
    HANGS("timed out"),

    /** Some runs timed out and the others missed it: no test ever failed on it. */
    SOMETIMES_HANGS("timed out in some runs only"),

    /** A test failed on it in some runs only. */
    FLAKY("killed in some runs only"),

    /** No run detected it. */
    MISSED("not detected"),
    ;

    val detected: Boolean get() = this == KILLED || this == HANGS

    companion object {
        fun of(outcomes: List<Outcome>): Verdict {
            require(outcomes.isNotEmpty()) { "No run saw the mutant" }
            val missed = Outcome.MISSED in outcomes
            return when {
                Outcome.KILLED in outcomes -> if (missed) FLAKY else KILLED
                Outcome.TIMED_OUT in outcomes -> if (missed) SOMETIMES_HANGS else HANGS
                else -> MISSED
            }
        }
    }
}

/** A version's full run, with the reruns of some of its classes. */
class MutationRuns(
    val full: MutationReport,
    reruns: List<MutationReport> = emptyList(),
) {
    data class Judged(
        val mutant: Mutant,
        val verdict: Verdict,
    )

    val judged: List<Judged>

    init {
        val outcomes = HashMap<MutantId, MutableList<Outcome>>()
        full.mutants.forEach { outcomes[it.id] = mutableListOf(it.outcome) }
        for (rerun in reruns) {
            for ((name, mutants) in rerun.byOuterClass) {
                // The same code makes the same mutants, so anything else measured another version.
                val before = full.byOuterClass[name].orEmpty().mapTo(HashSet()) { it.id }
                if (before != mutants.mapTo(HashSet()) { it.id }) {
                    throw GradleException("The rerun of $name has other mutants than the full run: not the same code")
                }
                mutants.forEach { outcomes.getValue(it.id) += it.outcome }
            }
        }
        judged = full.mutants.map { Judged(it, Verdict.of(outcomes.getValue(it.id))) }
    }
}

/**
 * A version against the one it started from (the baseline), over the packages both runs mutated:
 * the score of a package, or of all of them together, may not drop.
 *
 * Mutants of code that is the same in both versions are compared one by one, and a difference
 * counts only when each version's runs agree among themselves; an unsettled one is named and counts
 * the same for both. A mutant of changed code has no counterpart and counts towards its own
 * version's score, unless its runs disagree. With one run per version there is nothing to disagree
 * with, so a drop is only a suspicion: [differingClasses] is what to run again.
 */
class MutationComparison(
    private val baseline: MutationRuns,
    private val current: MutationRuns,
) {
    private data class Pair(
        val before: MutationRuns.Judged,
        val after: MutationRuns.Judged,
    ) {
        val site get() = after.mutant.id.site

        /** Detected before and not now. A timeout alone never outweighs a timeout in the other version. */
        val lost get() = isLoss(before.verdict, after.verdict)
        val inBoth get() = before.verdict.detected && after.verdict.detected
        val gained get() = isLoss(after.verdict, before.verdict)
        val unsettled get() =
            !lost && !gained && before.verdict != after.verdict &&
                (before.verdict == Verdict.FLAKY || after.verdict == Verdict.FLAKY)

        private fun isLoss(
            from: Verdict,
            to: Verdict,
        ) = when (from) {
            Verdict.KILLED -> to == Verdict.MISSED || to == Verdict.SOMETIMES_HANGS
            Verdict.HANGS -> to == Verdict.MISSED
            else -> false
        }
    }

    data class Row(
        val name: String,
        val baseline: MutantCounts?,
        val current: MutantCounts?,
    ) {
        val compared: Boolean get() = baseline != null && current != null
        val dropped: Boolean get() = baseline != null && current != null && current.isBelow(baseline)
    }

    private val pairs: List<Pair>
    private val onlyBefore: List<MutationRuns.Judged>
    private val onlyNow: List<MutationRuns.Judged>

    init {
        val before = baseline.judged.groupBy { it.mutant.id.site }
        val now = current.judged.groupBy { it.mutant.id.site }
        // A site with as many mutants in both versions is the same code; its mutants pair up in
        // bytecode order. Any other number means the method changed.
        val (same, changed) = (before.keys + now.keys).partition { before[it]?.size == now[it]?.size }
        pairs = same.flatMap { site -> inOrder(before.getValue(site)).zip(inOrder(now.getValue(site)), ::Pair) }
        onlyBefore = changed.flatMap { before[it].orEmpty() }
        onlyNow = changed.flatMap { now[it].orEmpty() }
    }

    private fun inOrder(judged: List<MutationRuns.Judged>) =
        judged.sortedWith(
            compareBy({
                it.mutant.id.indexes
                    .firstOrNull() ?: 0
            }, { it.mutant.line }),
        )

    private val sharedPackages = packagesOf(baseline) intersect packagesOf(current)

    val packages: List<Row> =
        (packagesOf(baseline) + packagesOf(current)).sorted().map { name ->
            Row(
                name,
                count(name, onlyBefore) { it.before }.takeIf { name in packagesOf(baseline) },
                count(name, onlyNow) { it.after }.takeIf { name in packagesOf(current) },
            )
        }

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

    /** Nothing in common: a comparison of these two says nothing, so it must not pass. */
    val comparesNothing: Boolean get() = overall.baseline?.total == 0 || overall.current?.total == 0

    val lost: List<String> = pairs.filter { it.lost }.map(::describe).sorted()
    val gained: List<String> = pairs.filter { it.gained }.map(::describe).sorted()
    val unsettled: List<String> = pairs.filter { it.unsettled }.map(::describe).sorted()

    /** Undetected mutants of code the baseline does not have in this form. */
    val missedInChangedCode: List<String> =
        onlyNow
            .filter { !it.verdict.detected && it.mutant.id.site.packageName in sharedPackages }
            .map { "${place(it.mutant)} (${it.verdict.label})" }
            .sorted()

    /** Classes in shared packages whose full runs differ in any mutant, whichever way. */
    val differingClasses: Set<String> =
        buildSet {
            pairs.filter { it.before.mutant.outcome != it.after.mutant.outcome }.mapTo(this) { it.site.outerClass }
            (onlyBefore + onlyNow)
                .map { it.mutant.id.site }
                .filter { it.packageName in sharedPackages }
                .mapTo(this) { it.outerClass }
        }

    private fun packagesOf(runs: MutationRuns) = runs.full.mutants.mapTo(HashSet()) { it.id.site.packageName }

    private fun count(
        packageName: String,
        unpaired: List<MutationRuns.Judged>,
        side: (Pair) -> MutationRuns.Judged,
    ): MutantCounts {
        val detected =
            pairs
                .filter { it.site.packageName == packageName }
                // Unless the pair is a loss or a gain, both versions count it alike.
                .map { if (it.lost || it.gained) side(it).verdict.detected else it.inBoth } +
                unpaired
                    .filter { it.mutant.id.site.packageName == packageName && it.verdict != Verdict.FLAKY }
                    .map { it.verdict.detected }
        return MutantCounts(detected.count { it }, detected.size)
    }

    private fun describe(pair: Pair) =
        "${place(pair.after.mutant)}: ${pair.before.verdict.label} → ${pair.after.verdict.label}"

    private fun place(mutant: Mutant) =
        with(mutant.id.site) { "`$mutatedClass.$method`, line ${mutant.line}: $description" }

    fun report(): String =
        buildString {
            appendLine("### Mutation score against the baseline")
            appendLine()
            appendLine("| Package | Baseline | This version | |")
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
            list("Mutants no longer detected", lost)
            list("Undetected mutants in new or changed code", missedInChangedCode)
            list("Mutants detected now and not before", gained)
            list("Unsettled, counted alike for both versions: runs of the same code disagree", unsettled)
        }

    private fun StringBuilder.list(
        title: String,
        items: List<String>,
    ) {
        if (items.isEmpty()) return
        appendLine()
        appendLine("$title (${items.size}):")
        appendLine()
        items.take(MAX_LISTED).forEach { appendLine("- $it") }
        if (items.size > MAX_LISTED) appendLine("- and ${items.size - MAX_LISTED} more; both reports have them all")
    }

    private companion object {
        /** A job's summary holds 1 MiB. */
        const val MAX_LISTED = 200
    }
}
