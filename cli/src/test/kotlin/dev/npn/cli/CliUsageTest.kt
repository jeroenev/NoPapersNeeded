package dev.npn.cli

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the command line refuses as a mistake in it (exit 2), and that it does so before it looks anything up. */
class CliUsageTest {
    @Test
    fun aMistakeInTheCommandLineIsFoundBeforeTheLibraryIsAsked() =
        runBlocking {
            CliRig().use { rig ->
                // Access is off: a command that got as far as asking for the library would exit 3. So
                // a mistake changes nothing, and lists nothing, whatever the library holds.
                suspend fun refused(
                    vararg argv: String,
                    says: String = "",
                ) {
                    val ran = rig.run(*argv)
                    val context = "${argv.toList()}\n$ran"
                    assertEquals(Exit.USAGE.code, ran.code, context)
                    assertEquals("", ran.out, context)
                    assertTrue(says in ran.err, context)
                    if ("--json" in argv) ran.error(Exit.USAGE)
                }
                refused("list", "--limit", "-1")
                refused("list", "--offset", "-1")
                refused("search", "bill", "--limit", "-1")
                refused("fields", "--limit", "-1")
                refused("set", "=a", "00000000")

                // A blank search, which is not the whole library.
                refused("search", " ")
                refused("search", " ", "--json")
                refused("search", " ", "--limit", "0", "--json")
                refused("search", "", "\t", "--json")
                refused("list", "-q", " ", "--json")

                // An option, which is never taken as the value of another.
                refused("list", "--tag", "--json")
                refused("list", "--not-tag", "--ids", "--json")
                refused("list", "--any-tag", "--untagged", "--json")
                refused("list", "-q", "--json")
                refused("list", "--folder", "--json")
                refused("list", "--sort", "--asc", "--json")
                refused("list", "--field", "--json")
                refused("list", "--view", "--json")
                refused("fields", "--values", "--json")
                val bill = rig.outside("bill.pdf", CliRig.pdf("A bill")).toString()
                refused("import", bill, "--tag", "--dry-run", "--json")

                // A field given twice.
                refused("set", "notes=a", "notes=b", "00000000", says = "twice")
                refused("set", "notes=a", "NOTES=b", "00000000", says = "twice")
                val letter = rig.outside("letter.pdf", CliRig.pdf("A letter")).toString()
                refused("import", letter, "--set", "notes=a", "--set", "notes=b", says = "twice")
                refused("list", "--field", "correspondent=Acme", "--field", "correspondent=Other", says = "twice")
                refused("list", "--from", "docDate=2026-01-01", "--from", "docDate=2026-02-01", says = "twice")
            }
        }

    @Test
    fun exportWithoutATargetIsAUsageErrorWhateverTheIds() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                for (argv in listOf(
                    listOf("export", "00000000"),
                    listOf("export", "00000000", "--dir", rig.dir.resolve("nowhere").toString()),
                )) {
                    val ran = rig.run(*argv.toTypedArray())
                    assertEquals(Exit.USAGE.code, ran.code, "$argv\n$ran")
                }
            }
        }
}
