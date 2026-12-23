package dev.npn.core

import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.io.File
import kotlin.test.Test

/**
 * No import cycle between the packages of `core` (ARCHITECTURE.md, section 3): each can be read, and
 * tested, knowing only the ones below it.
 *
 * A source scan over every main source set, platform ones included, as an `actual` can close a cycle
 * the common code does not have. It reads imports and fully qualified names in code, not comments. A
 * package counts with its subpackages: `core.app` and `core.app.aiedit` use each other by design.
 */
class PackageCycleTest {
    @Test
    fun corePackagesFormNoCycle() {
        val sourceSets = File("src").listFiles { it.isDirectory && it.name.endsWith("Main") }.orEmpty().toList()
        sourceSets.map { it.name } shouldContainAll listOf("commonMain", "jvmSharedMain", "androidMain", "desktopMain")
        val references =
            sourceSets
                .flatMap { set -> set.walkTopDown().filter { it.isFile && it.extension == "kt" } }
                .flatMap { references(it.path, it.readText()) }
        references.size shouldBeGreaterThan 500

        // Each entry names the packages, the way back and the lines to change.
        cycles(references).joinToString("\n") shouldBe ""
    }

    @Test
    fun theImportThatClosesTheCyclesIsNamedAlone() {
        val layers =
            references("Db.kt", "package dev.npn.core.db\nimport dev.npn.core.fs.NpnPaths") +
                references("Index.kt", "package dev.npn.core.index\nval dao: dev.npn.core.db.TagDao? = null") +
                references("Engine.kt", "package dev.npn.core.sync.engine\nimport dev.npn.core.index.*") +
                references(
                    "Session.kt",
                    """
                    package dev.npn.core.app
                    import dev.npn.core.sync.engine.Engine as E
                    import dev.npn.core.index.Indexer
                    import dev.npn.core.db.TagDao
                    """.trimIndent(),
                )
        cycles(layers) shouldBe emptyList()

        cycles(layers + references("Rows.kt", "package dev.npn.core.db\n\nimport dev.npn.core.app.Doc")) shouldBe
            listOf(
                "db -> app closes the cycle db -> app -> db:\n    Rows.kt:3: import dev.npn.core.app.Doc",
            )
    }

    @Test
    fun aCommentAndThePackageItselfAreNoReference() {
        references(
            "Index.kt",
            """
            package dev.npn.core.index
            import dev.npn.core.index.Indexer
            /** Drives [dev.npn.core.app.LibrarySession]. */
            // See dev.npn.core.app.SessionGraph.
            /*
             * dev.npn.core.sync.SyncEngine
             */
            val a = 1 // as dev.npn.core.app.Filters
            """.trimIndent(),
        ) shouldBe emptyList()
    }

    /** One line of [from]'s source that names something in package [to]. */
    private data class Reference(
        val from: String,
        val to: String,
        val line: String,
    )

    private fun references(
        path: String,
        source: String,
    ): List<Reference> {
        val from = checkNotNull(PACKAGE.find(source)) { "$path is in no package under dev.npn.core" }.groupValues[1]
        return source.lines().flatMapIndexed { index, line ->
            val code = line.trim().takeUnless { it.startsWith("*") || it.startsWith("/*") }.orEmpty()
            CORE_NAME
                .findAll(code.substringBefore("//"))
                .map { it.groupValues[1] }
                .filter { it != from }
                .distinct()
                .map { Reference(from, it, "$path:${index + 1}: $code") }
                .toList()
        }
    }

    /**
     * The dependencies to undo for [references] to form no cycle, each with the way back it closes and
     * its lines. Undone first is the one that leaves the fewest dependencies on a cycle, and of those
     * the one with the fewest lines: a new import that closes cycles through half the packages is
     * named alone, not with every dependency it now makes circular.
     */
    private fun cycles(references: List<Reference>): List<String> {
        val lines = references.groupBy({ it.from to it.to }, { it.line }).toMutableMap()
        return buildList {
            while (true) {
                val closing =
                    circular(lines.keys).minWithOrNull(
                        compareBy({ circular(lines.keys - it).size }, { lines.getValue(it).size }),
                    ) ?: break
                val (from, to) = closing
                val cycle = (listOf(from) + path(to, from, lines.keys).orEmpty()).joinToString(" -> ")
                val named = lines.remove(closing).orEmpty().joinToString("\n") { "    $it" }
                add("$from -> $to closes the cycle $cycle:\n$named")
            }
        }
    }

    /** Those of [edges] that lie on a cycle. */
    private fun circular(edges: Set<Pair<String, String>>): List<Pair<String, String>> =
        edges.filter { (from, to) -> path(to, from, edges) != null }

    /** The packages on a shortest way from [start] to [end] along [edges], both included; null for none. */
    private fun path(
        start: String,
        end: String,
        edges: Set<Pair<String, String>>,
    ): List<String>? {
        val seen = hashSetOf(start)
        var paths = listOf(listOf(start))
        while (paths.isNotEmpty()) {
            paths.firstOrNull { it.last() == end }?.let { return it }
            paths =
                paths.flatMap { path ->
                    edges.filter { (from, to) -> from == path.last() && seen.add(to) }.map { (_, to) -> path + to }
                }
        }
        return null
    }

    private companion object {
        val PACKAGE = Regex("""^package dev\.npn\.core\.([a-z]\w*)""", RegexOption.MULTILINE)
        val CORE_NAME = Regex("""\bdev\.npn\.core\.([a-z]\w*)""")
    }
}
