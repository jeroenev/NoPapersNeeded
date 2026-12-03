package dev.npn.cli

import dev.npn.core.util.NpnJson
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the command line refuses as a mistake in it (exit 2), and that it does so before it looks anything up. */
class CliUsageTest {
    @Test
    fun aBlankSearchIsAUsageErrorNotTheWholeLibrary() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                for (argv in listOf(
                    listOf("search", " "),
                    listOf("search", " ", "--limit", "0"),
                    listOf("search", "", "\t"),
                    listOf("list", "-q", " "),
                )) {
                    val ran = rig.run(*argv.toTypedArray(), "--json")
                    assertEquals(Exit.USAGE.code, ran.code, "$argv\n$ran")
                    assertEquals("", ran.out, "$argv\n$ran")
                }
            }
        }

    @Test
    fun anOptionIsNeverTakenAsTheValueOfAnother() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                val before = rig.libraryState()
                for (argv in listOf(
                    listOf("list", "--tag", "--json"),
                    listOf("list", "--not-tag", "--ids", "--json"),
                    listOf("list", "--any-tag", "--untagged", "--json"),
                    listOf("list", "-q", "--json"),
                    listOf("list", "--folder", "--json"),
                    listOf("list", "--sort", "--asc", "--json"),
                    listOf("list", "--field", "--json"),
                    listOf("list", "--view", "--json"),
                    listOf("fields", "--values", "--json"),
                    listOf("import", rig.dir.resolve("bill.pdf").toString(), "--tag", "--dry-run", "--json"),
                )) {
                    val ran = rig.run(*argv.toTypedArray())
                    assertEquals(Exit.USAGE.code, ran.code, "$argv\n$ran")
                    val error = NpnJson.Lenient.decodeFromString(ErrorJson.serializer(), ran.err)
                    assertEquals("USAGE", error.error.code, "$argv\n$ran")
                }
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun aFieldGivenTwiceIsAUsageError() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                val before = rig.libraryState()
                for (argv in listOf(
                    listOf("set", "notes=a", "notes=b", bill),
                    listOf("set", "notes=a", "NOTES=b", bill),
                    listOf("import", rig.dir.resolve("letter.pdf").toString(), "--set", "notes=a", "--set", "notes=b"),
                    listOf("list", "--field", "correspondent=Acme", "--field", "correspondent=Other"),
                    listOf("list", "--from", "docDate=2026-01-01", "--from", "docDate=2026-02-01"),
                )) {
                    val ran = rig.run(*argv.toTypedArray())
                    assertEquals(Exit.USAGE.code, ran.code, "$argv\n$ran")
                    assertTrue("twice" in ran.err, "$argv\n$ran")
                }
                assertEquals(before, rig.libraryState())
                assertEquals(emptyMap(), rig.listed().getValue(bill).fields - "correspondent")
            }
        }

    @Test
    fun aMistakeInTheCommandLineIsFoundBeforeTheLibraryIsAsked() =
        runBlocking {
            CliRig().use { rig ->
                // Access is off: a command that got as far as asking for the library would exit 3.
                for (argv in listOf(
                    listOf("list", "--limit", "-1"),
                    listOf("list", "--offset", "-1"),
                    listOf("search", "bill", "--limit", "-1"),
                    listOf("fields", "--limit", "-1"),
                    listOf("set", "notes=a", "notes=b", "00000000"),
                    listOf("set", "=a", "00000000"),
                    listOf("list", "--field", "notes=a", "--field", "notes=b"),
                    listOf("list", "--tag", "--json"),
                    listOf("search", " "),
                )) {
                    val ran = rig.run(*argv.toTypedArray())
                    assertEquals(Exit.USAGE.code, ran.code, "$argv\n$ran")
                }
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
