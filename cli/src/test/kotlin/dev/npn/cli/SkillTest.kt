package dev.npn.cli

import com.github.ajalt.clikt.command.parse
import dev.npn.core.settings.CliAccess
import dev.npn.core.settings.CliInstall
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** The id the examples use for "some document"; tests put a real one in its place. */
internal const val EXAMPLE_ID = "7f3a9c12"

/** An example's command line as a shell would split it, up to a redirection. */
internal object Examples {
    fun argv(line: String): List<String> {
        val words = ArrayList<String>()
        val word = StringBuilder()
        var quoted = false
        var any = false
        for (c in line) {
            when {
                c == '"' -> {
                    quoted = !quoted
                    any = true
                }

                c == ' ' && !quoted -> {
                    if (any) words += word.toString()
                    word.clear()
                    any = false
                }

                (c == '>' || c == '<') && !quoted -> {
                    return words
                }

                else -> {
                    word.append(c)
                    any = true
                }
            }
        }
        if (any) words += word.toString()
        return words
    }
}

class SkillTest {
    private val install = CliInstall(version = "1.2.3", invocation = PROGRAM)

    @Test
    fun everyExampleParsesWithTheRealParser() =
        runBlocking {
            val examples = CommandCatalog.entries().flatMap { entry -> entry.command.examples.map { entry.path to it } }
            assertTrue(examples.size > 20, "examples: ${examples.size}")
            for ((path, example) in examples) {
                val argv = Examples.argv(example.args)
                assertTrue(argv.joinToString(" ").startsWith(path), "${example.args} is not an example of $path")
                // Parsed, never run: a gate that refuses everything stands in for the library.
                val tree = commandTree(parseOnly())
                val parsed = runCatching { tree.parse(argv) }.exceptionOrNull()
                // A command that needs no library just runs, into nowhere.
                if (parsed != null && parsed !is ParsedOnly) fail("${example.args} does not parse: $parsed")
            }
        }

    @Test
    fun everyCommandHasAnExampleAndASummary() {
        for (entry in CommandCatalog.entries()) {
            assertTrue(entry.command.summary.endsWith("."), entry.path)
            if (entry.command !is LocalCommand) {
                assertTrue(
                    entry.command.examples.isNotEmpty(),
                    "${entry.path} has no example",
                )
            }
        }
    }

    @Test
    fun theSkillDescribesEveryCommandAndTellsTheAgentToAskForTheMode() {
        val skill = Skill.render(install)
        assertTrue(skill.startsWith("---\nname: no-papers-needed\n"), skill.take(80))
        for (entry in CommandCatalog.entries()) assertTrue("### `${entry.path}`" in skill, entry.path)
        assertTrue("status --json" in skill)
        for (mode in CliAccess.entries) assertTrue("`${mode.name}`" in skill, mode.name)
    }

    @Test
    fun theSkillTellsTheInvocationOfThisInstall() {
        val flatpak = Skill.render(CliInstall("1.2.3", "flatpak run io.github.jeroenev.NoPapersNeeded"))
        assertTrue("`flatpak run io.github.jeroenev.NoPapersNeeded <command>`" in flatpak)
    }

    /**
     * The skill as committed under `src/test/resources/skill/`, so a change to a command shows in
     * review as a change to what an agent is told. `NPN_SKILL_GOLDEN=1` rewrites it.
     */
    @Test
    fun theSkillMatchesTheCommittedOne() {
        val folder = File(System.getProperty("npn.cli.goldenDir") ?: "src/test/resources/skill")
        val rendered = Skill.render(install)
        val file = File(folder, "SKILL.md")
        if (System.getenv("NPN_SKILL_GOLDEN") == "1") {
            Files.createDirectories(folder.toPath())
            file.writeText(rendered)
        } else {
            assertTrue(file.isFile, "No ${file.path}: run with NPN_SKILL_GOLDEN=1 to write it")
            assertEquals(
                file.readText(),
                rendered,
                "The skill changed: run with NPN_SKILL_GOLDEN=1 and review the diff",
            )
        }
    }

    private class ParsedOnly : RuntimeException()

    /** A context whose gate stops a command the moment it asks for the library: it parsed. */
    private fun parseOnly(): CliContext {
        val gate =
            object : LibraryGate {
                override suspend fun <T> reading(block: suspend (LibraryReads) -> T): T = throw ParsedOnly()

                override suspend fun <T> writing(block: suspend (LibraryWrites) -> T): T = throw ParsedOnly()
            }
        val io =
            CliIo(
                java.io.PrintStream(java.io.OutputStream.nullOutputStream()),
                java.io.PrintStream(java.io.OutputStream.nullOutputStream()),
                ByteArray(0).inputStream(),
                Path.of(""),
            )
        return CliContext(io, CliAccess.READ_WRITE, install, gate, dev.npn.core.util.NpnLog.None, Host.COMMAND)
    }
}
