import org.gradle.api.GradleException
import java.io.File
import kotlin.math.roundToLong

/** Which part of a split run this is: `2/6` on the command line. */
data class Shard(
    val number: Int,
    val count: Int,
) {
    init {
        require(count >= 1 && number in 1..count) { "Not a shard: $number/$count" }
    }

    override fun toString() = "$number/$count"

    companion object {
        fun parse(text: String): Shard {
            val parts = text.split('/').map { it.trim().toIntOrNull() }
            val (number, count) = parts.takeIf { it.size == 2 } ?: listOf(null, null)
            require(number != null && count != null) { "Not a shard: '$text'. Write it as 2/6." }
            return Shard(number, count)
        }
    }
}

/**
 * What mutating a class costs, in seconds of one PIT test process. PIT reports no time per mutant,
 * so this is fitted to whole runs: 1 s a mutant some test covers, 60 ms a test run against it, and
 * the 8 s or so a timeout waits. It came within 16% of each package's measured time.
 *
 * The committed table (`core/mutation/costs.tsv`) only decides how even the shards are. A class it
 * does not know is priced by its bytecode, so an old table makes a run slower, never incomplete.
 */
object MutationCosts {
    private const val COVERED_MUTANT = 1.0
    private const val TEST_RUN = 0.06
    private const val TIMEOUT = 8.0

    fun of(mutants: List<Mutant>): Double =
        mutants.sumOf {
            when {
                it.outcome == Outcome.TIMED_OUT -> TIMEOUT
                it.testsRun == 0 -> 0.0
                else -> COVERED_MUTANT + TEST_RUN * it.testsRun
            }
        }

    fun table(report: MutationReport): String =
        buildString {
            append("# Seconds one test process spends mutating a class (MutationCosts in buildSrc): how\n")
            append("# mutation.yml balances its shards. Refresh from a full run's report:\n")
            append("# ./gradlew :core:updateMutationCosts -Pnpn.mutation.report=<mutations.xml>\n")
            report.byOuterClass.toSortedMap().forEach { (name, mutants) ->
                append("$name\t${of(mutants).roundToLong()}\n")
            }
        }

    fun parse(table: String): Map<String, Double> =
        table
            .lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.substringBefore('\t') to line.substringAfter('\t').toDouble() }

    /** The cost of each class of [bytes] (its bytecode's size): measured, else at the measured ones' rate. */
    fun estimate(
        bytes: Map<String, Long>,
        measured: Map<String, Double>,
    ): Map<String, Double> {
        val known = bytes.filterKeys { it in measured }
        val perByte =
            if (known.isEmpty()) {
                1.0
            } else {
                known.keys.sumOf { measured.getValue(it) } /
                    known.values.sum().coerceAtLeast(1)
            }
        return bytes.mapValues { (name, size) -> measured[name] ?: (size * perByte) }
    }
}

/** Splits classes into groups of about the same cost: the dearest first, each to the cheapest group. */
object BalancedSplit {
    fun of(
        costs: Map<String, Double>,
        count: Int,
    ): List<List<String>> {
        val groups = List(count) { mutableListOf<String>() }
        val totals = DoubleArray(count)
        costs.entries
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
            .forEach { (name, cost) ->
                val cheapest = totals.indices.minBy { totals[it] }
                groups[cheapest] += name
                totals[cheapest] += cost
            }
        return groups.map { it.sorted() }
    }
}

/** The outer classes a run may mutate, from the compiled classes, with their bytecode's size. */
object MutableClasses {
    /** PIT's globs: `*` is any run of characters, dots and `$` included. */
    private fun regex(glob: String) = Regex(glob.split('*').joinToString(".*") { Regex.escape(it) })

    fun find(
        classDirs: List<File>,
        targets: List<String>,
        excluded: List<String>,
    ): Map<String, Long> {
        val wanted = targets.map(::regex)
        val unwanted = excluded.map(::regex)
        val bytes = HashMap<String, Long>()
        for (dir in classDirs) {
            dir.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { file ->
                val name =
                    file
                        .relativeTo(dir)
                        .invariantSeparatorsPath
                        .removeSuffix(".class")
                        .replace('/', '.')
                if (wanted.any { it.matches(name) } && unwanted.none { it.matches(name) }) {
                    bytes.merge(outerClassOf(name), file.length(), Long::plus)
                }
            }
        }
        return bytes
    }

    /** The PIT globs for exactly [outerClasses], their nested classes included and no namesakes. */
    fun globs(outerClasses: List<String>): List<String> = outerClasses.flatMap { listOf(it, "$it$*") }
}

/**
 * How one run was split: every class it may mutate and the shard that has it. Each shard writes the
 * whole split beside its report, so the merge can tell that the shards agreed and that none is missing.
 */
data class ShardManifest(
    val shard: Shard,
    val shardOfClass: Map<String, Int>,
) {
    val classes: List<String> get() = shardOfClass.filterValues { it == shard.number }.keys.sorted()

    fun write(file: File) {
        file.writeText(
            shardOfClass.toSortedMap().entries.joinToString("\n", "shard\t$shard\n", "\n") { "${it.key}\t${it.value}" },
        )
    }

    companion object {
        const val FILE = "shard.tsv"

        fun of(
            shard: Shard,
            costs: Map<String, Double>,
        ) = ShardManifest(
            shard,
            BalancedSplit
                .of(costs, shard.count)
                .flatMapIndexed { index, classes -> classes.map { it to index + 1 } }
                .toMap(),
        )

        fun read(file: File): ShardManifest {
            if (!file.isFile) throw GradleException("No shard manifest at $file")
            val rows =
                file.readLines().filter { it.isNotBlank() }.map {
                    it.substringBefore('\t') to
                        it.substringAfter('\t')
                }
            if (rows.firstOrNull()?.first != "shard") throw GradleException("$file is not a shard manifest")
            return ShardManifest(
                Shard.parse(rows.first().second),
                rows.drop(1).associate { (name, shard) -> name to shard.toInt() },
            )
        }
    }
}

/** Puts the shards of one run back together, and refuses anything short of the whole run. */
object ShardMerge {
    const val REPORT = "mutations.xml"
    const val EMPTY_REPORT = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<mutations partial=\"true\">\n</mutations>\n"

    /**
     * The shards' directories in [root], or [root] itself where it holds a shard's files: the workflow
     * downloads several artifacts each into a directory of its own, but a single one straight into the
     * directory asked for, among PIT's own directories.
     */
    fun shardsIn(root: File): List<File> =
        if (File(root, ShardManifest.FILE).isFile) {
            listOf(root)
        } else {
            root
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory }
                .sorted()
        }

    /** The merged `mutations.xml` of the shards in [dirs], each holding a report and its manifest. */
    fun merge(dirs: List<File>): String {
        checkReport(dirs.isNotEmpty()) { "No shard reports to merge" }
        val shards = dirs.map { it to ShardManifest.read(File(it, ShardManifest.FILE)) }
        val split = shards.first().second
        val count = split.shard.count
        shards.forEach { (dir, manifest) ->
            checkReport(manifest.shard.count == count && manifest.shardOfClass == split.shardOfClass) {
                "The shards split the classes differently: ${dirs.first()} and $dir"
            }
        }
        val numbers = shards.map { it.second.shard.number }
        val missing = (1..count).toList() - numbers.toSet()
        checkReport(missing.isEmpty()) {
            "The run is incomplete: no report from shard ${missing.joinToString()} of $count"
        }
        checkReport(numbers.size == count) { "A shard is there twice: ${numbers.sorted()}" }
        val total = shards.sumOf { (dir, manifest) -> mutantsOfItsOwn(dir, manifest) }
        checkReport(total > 0) { "No shard mutated anything" }
        return buildString {
            append(EMPTY_REPORT.substringBefore("</mutations>"))
            shards.sortedBy { it.second.shard.number }.forEach { (dir, _) ->
                append(body(File(dir, REPORT).readText()).trim()).append('\n')
            }
            append("</mutations>\n")
        }
    }

    private fun mutantsOfItsOwn(
        dir: File,
        manifest: ShardManifest,
    ): Int {
        val report = MutationReport.read(File(dir, REPORT))
        val strangers = report.byOuterClass.keys - manifest.classes.toSet()
        if (strangers.isNotEmpty()) {
            throw GradleException("Shard ${manifest.shard} mutated classes that are not its own: ${strangers.sorted()}")
        }
        return report.mutants.size
    }

    private fun body(xml: String): String {
        val start = xml.indexOf('>', xml.indexOf("<mutations")) + 1
        val end = xml.lastIndexOf("</mutations>")
        return if (end < start) "" else xml.substring(start, end)
    }
}
