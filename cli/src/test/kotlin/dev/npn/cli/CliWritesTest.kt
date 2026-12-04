package dev.npn.cli

import dev.npn.core.app.LibraryFilter
import dev.npn.core.app.SavedView
import dev.npn.core.index.MetadataWriteBlocked
import dev.npn.core.index.WriteBlock
import dev.npn.core.settings.CliAccess
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the commands that change the library report, item by item, and the exit code they end with. */
class CliWritesTest {
    private fun ResultsJson.outcomes(): Map<String, String> = results.associate { (it.id ?: it.item) to it.outcome }

    private fun ResultsJson.detail(id: String): String =
        checkNotNull(results.single { (it.id ?: it.item) == id }.detail)

    /** What a library that refuses changes throws. */
    private fun refused(): Nothing = throw MetadataWriteBlocked(WriteBlock.entries.first(), "refused")

    @Test
    fun tagRemoveTakesOffEachDocumentsOwnSpelling() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            // Spelled another way on the letter, as another device may have written it.
            rig.withLibrary { it.addTag(listOf(letter), "Invoice") }

            val removed = rig.run("tag", "remove", "INVOICE", bill, letter, "--json").results()
            assertEquals(mapOf(bill to ResultJson.DONE, letter to ResultJson.DONE), removed.outcomes())
            val listed = rig.listed()
            assertEquals(emptyList(), listed.getValue(bill).tags)
            assertEquals(emptyList(), listed.getValue(letter).tags)
        }

    @Test
    fun tagAddKeepsTheLibrarysSpellingOfATag() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val added = rig.run("tag", "add", "INVOICE", bill, letter, "--json").results()
            assertEquals(mapOf(bill to ResultJson.UNCHANGED, letter to ResultJson.DONE), added.outcomes())
            assertEquals(listOf("invoice"), rig.listed().getValue(letter).tags)
            val tags = rig.run("tags", "--json").json(TagsJson.serializer())
            assertEquals(listOf("invoice" to 2), tags.tags.map { it.name to it.count })
        }

    @Test
    fun fillOnlyPlansAndReportsOnlyTheFieldsADocumentLacks() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val before = rig.libraryState()
            val both = arrayOf("correspondent=Other", "docDate=2026-01-01", bill, letter)
            val dry = rig.run("set", *both, "--fill-only", "--dry-run", "--json").results()
            assertEquals(mapOf(bill to ResultJson.WOULD, letter to ResultJson.WOULD), dry.outcomes())
            assertFalse("correspondent" in dry.detail(bill), dry.toString())
            assertTrue("docDate" in dry.detail(bill), dry.toString())
            assertTrue("correspondent" in dry.detail(letter), dry.toString())
            val nothing =
                rig
                    .run(
                        "set",
                        "correspondent=Other",
                        bill,
                        "--fill-only",
                        "--dry-run",
                        "--json",
                    ).results()
            assertEquals(mapOf(bill to ResultJson.UNCHANGED), nothing.outcomes())
            assertEquals(before, rig.libraryState())

            val unchanged = rig.run("set", "correspondent=Other", bill, "--fill-only", "--json").results()
            assertEquals(mapOf(bill to ResultJson.UNCHANGED), unchanged.outcomes())
            val filled = rig.run("set", *both, "--fill-only", "--json").results()
            assertEquals(mapOf(bill to ResultJson.DONE, letter to ResultJson.DONE), filled.outcomes())
            assertFalse("correspondent" in filled.detail(bill), filled.toString())
            val listed = rig.listed()
            assertEquals(mapOf("correspondent" to "Acme", "docDate" to "2026-01-01"), listed.getValue(bill).fields)
            assertEquals(
                mapOf("correspondent" to "Other", "docDate" to "2026-01-01"),
                listed.getValue(letter).fields,
            )
        }

    @Test
    fun fillOnlyRefusesAClear() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val before = rig.libraryState()
            // --fill-only never clears: a clear with it is a mistake, not a document that has its fields.
            for (dryRun in listOf(emptyList(), listOf("--dry-run"))) {
                val ran =
                    rig.run("set", "notes=", "docDate=2026-01-01", letter, "--fill-only", *dryRun.toTypedArray())
                ran.exits(Exit.USAGE)
                assertTrue("notes=" in ran.err, ran.toString())
            }
            assertEquals(before, rig.libraryState())
            assertEquals(mapOf("correspondent" to "Acme"), rig.listed().getValue(bill).fields)
        }

    @Test
    fun setOfAValueADocumentHasAlreadyIsUnchangedAndWritesNothing() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()

            suspend fun history(id: String) =
                rig
                    .run("show", id, "--history", "--json")
                    .json(ShowJson.serializer())
                    .history
                    .orEmpty()
            val before = history(bill)

            val again = rig.run("set", "correspondent=Acme", "notes=", bill, letter, "--json").results()
            assertEquals(mapOf(bill to ResultJson.UNCHANGED, letter to ResultJson.DONE), again.outcomes())
            assertEquals("is so already", again.detail(bill))
            assertEquals(before, history(bill))
            // Only what changes is written, and said: the letter had no notes to clear.
            assertEquals("correspondent = Acme", again.detail(letter))
            assertEquals(1, history(letter).count { "field" in it.change }, history(letter).toString())

            // Of several fields, the ones it has are left out.
            val partly = rig.run("set", "correspondent=Acme", "docDate=2026-02-01", bill, "--dry-run", "--json")
            assertEquals("docDate = 2026-02-01", partly.results().detail(bill))
        }

    @Test
    fun renameToABlankNameIsAUsageError() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val before = rig.libraryState()
            for (blank in listOf("", "   ")) {
                rig.run("rename", bill, blank, "--json").exits(Exit.USAGE)
            }
            assertEquals(before, rig.libraryState())
        }

    @Test
    fun aDocumentGivenTwiceIsOneItem() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val dry =
                rig.run(
                    "tag",
                    "add",
                    "todo",
                    bill,
                    bill.take(10),
                    "-",
                    "--dry-run",
                    "--json",
                    stdin = "$bill\n".toByteArray(),
                )
            assertEquals(1, dry.results().results.size, dry.toString())
            val out = Files.createDirectories(rig.dir.resolve("out"))
            rig.run("export", bill, bill.take(9), "--dir", out.toString()).exits()
            assertEquals(1, Files.list(out).use { it.count() })
        }

    @Test
    fun aTrashedDocumentsMetadataIsLeftAsItIs() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            rig.run("trash", bill).exits()
            val before = rig.run("show", bill, "--json").json(ShowJson.serializer()).document
            for (
            argv in listOf(
                listOf("tag", "add", "todo", bill, letter),
                listOf("tag", "remove", "invoice", bill, letter),
                listOf("mark", "reviewed", bill, letter),
                listOf("set", "notes=hello", bill, letter),
            )
            ) {
                val ran = rig.run(*(argv + "--json").toTypedArray()).results()
                val trashed = ran.results.single { (it.id ?: it.item) == bill }
                assertEquals(ResultJson.UNCHANGED, trashed.outcome, "$argv: $ran")
                assertEquals("in the trash", trashed.detail, "$argv: $ran")
            }
            assertEquals(before, rig.run("show", bill, "--json").json(ShowJson.serializer()).document)
        }

    @Test
    fun anItemTheLibraryRefusedEndsTheCommandWithEight() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val imported = rig.importStdin("third.pdf", CliRig.pdf("A third one")).results()
            val third = checkNotNull(imported.results.single().id)
            // The library refuses changes from the second document on.
            val ran =
                rig.runWrapped("trash", bill, letter, third, "--json", writes = { real ->
                    object : LibraryWrites by real {
                        override suspend fun trash(docId: String): Boolean =
                            if (docId == bill) real.trash(docId) else refused()
                    }
                })
            val results = ran.results(Exit.WRITE_BLOCKED)
            assertEquals(
                mapOf(bill to ResultJson.DONE, letter to ResultJson.FAILED, third to ResultJson.FAILED),
                results.outcomes(),
            )
            assertTrue(results.detail(third).startsWith("not tried"), results.toString())
        }

    @Test
    fun onceTheLibraryRefusesOneChangeTheChangesAfterAreNotTried() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val refusing = { real: LibraryWrites ->
                object : LibraryWrites by real {
                    override suspend fun applyEdits(
                        docIds: List<String>,
                        addTags: List<String>,
                        fields: Map<String, String?>,
                        fillOnly: Boolean,
                    ): Unit = refused()
                }
            }
            // Two changes, each its own transaction: the bill has the correspondent, so it gets only the notes.
            val set =
                rig.runWrapped("set", "correspondent=Acme", "notes=x", bill, letter, "--json", writes = refusing)
            val results = set.results(Exit.WRITE_BLOCKED)
            assertEquals(mapOf(bill to ResultJson.FAILED, letter to ResultJson.FAILED), results.outcomes())
            assertEquals(1, results.results.count { it.detail.orEmpty().startsWith("not tried") }, set.toString())

            // An import the library took, whose tags it refused: the imports after it are not tried.
            val first = rig.outside("first.pdf", CliRig.pdf("First of two"))
            val second = rig.outside("second.pdf", CliRig.pdf("Second of two"))
            val imported =
                rig.runWrapped(
                    "import",
                    first.toString(),
                    second.toString(),
                    "--tag",
                    "todo",
                    "--json",
                    writes = refusing,
                )
            val outcomes = imported.results(Exit.WRITE_BLOCKED).results
            assertEquals(listOf(ResultJson.FAILED, ResultJson.FAILED), outcomes.map { it.outcome })
            assertTrue(outcomes[0].detail.orEmpty().startsWith("imported as"), imported.toString())
            assertTrue(outcomes[1].detail.orEmpty().startsWith("not tried"), imported.toString())
        }

    @Test
    fun importOfADuplicateSaysItsTagsAndFieldsWereNotSet() =
        rigTest { rig ->
            rig.twoDocuments()
            val again = rig.run("import", rig.dir.resolve("bill.pdf").toString(), "--tag", "todo", "--json")
            val result = again.results().results.single()
            assertEquals(ResultJson.DUPLICATE, result.outcome)
            assertTrue(
                result.detail.orEmpty().let { "not" in it && "tags" in it },
                result.toString(),
            )
        }

    @Test
    fun aDryRunOfAnImportFromStdinLeavesNoTemporaryFile() =
        rigTest { rig ->
            rig.allow(CliAccess.READ_ONLY)
            // Bytes no other test has, so a copy of them is this run's own.
            val bytes = CliRig.pdf("Dry run ${System.nanoTime()}")
            val dry = rig.run("import", "--name", "scan.pdf", "-", "--dry-run", "--json", stdin = bytes).results()
            assertEquals(ResultJson.WOULD, dry.results.single().outcome)
            val tmp = Path.of(System.getProperty("java.io.tmpdir"))
            val left =
                Files.list(tmp).use { files ->
                    files
                        .filter { it.name.startsWith("npn-") && Files.isRegularFile(it) }
                        .filter { runCatching { Files.readAllBytes(it).contentEquals(bytes) }.getOrDefault(false) }
                        .toList()
                }
            assertEquals(emptyList(), left)
        }

    @Test
    fun restoreOnALibraryThatRefusesChangesEndsWithEight() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            rig.run("trash", bill, letter).exits()
            val ran =
                rig.runWrapped("restore", bill, letter, "--json", writes = { real ->
                    object : LibraryWrites by real {
                        override suspend fun restore(docId: String): Unit = refused()
                    }
                })
            val results = ran.results(Exit.WRITE_BLOCKED)
            assertEquals(mapOf(bill to ResultJson.FAILED, letter to ResultJson.FAILED), results.outcomes())
            assertTrue(results.detail(letter).startsWith("not tried"), results.toString())
            assertEquals(setOf(bill, letter), rig.listed("--trashed").keys)
        }

    @Test
    fun restoreSaysWhichDocumentsCameBack() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            rig.run("trash", bill, letter).exits()
            // The letter is not restored, as when its file is gone from the trash.
            val partial =
                rig.runWrapped("restore", bill, letter, "--json", writes = { real ->
                    object : LibraryWrites by real {
                        override suspend fun restore(docId: String) {
                            if (docId == bill) real.restore(docId)
                        }
                    }
                })
            assertEquals(
                mapOf(bill to ResultJson.DONE, letter to ResultJson.FAILED),
                partial.results(Exit.PARTIAL).outcomes(),
            )
            assertEquals(setOf(bill), rig.listed().keys)

            // A document that is gone once restored is not reported back.
            val vanished =
                rig.runWrapped("restore", letter, "--json", writes = { real ->
                    object : LibraryWrites by real {
                        var restored = false

                        override suspend fun restore(docId: String) {
                            real.restore(docId)
                            restored = true
                        }

                        override suspend fun document(docId: String) = if (restored) null else real.document(docId)
                    }
                })
            assertEquals(
                ResultJson.FAILED,
                vanished
                    .results(Exit.FAILED)
                    .results
                    .single()
                    .outcome,
            )
        }

    @Test
    fun aTagFilterNamesTheTagAsTheLibrarySpellsItAsTagAddDoes() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            assertEquals(listOf(bill), rig.run("list", "--tag", "Invoice", "--ids").lines)
            assertEquals(listOf(bill), rig.run("list", "--any-tag", "INVOICE", "--ids").lines)
            // What `list --not-tag Invoice --ids | tag add todo -` tags: never a document tagged invoice.
            assertEquals(listOf(letter), rig.run("list", "--not-tag", "Invoice", "--ids").lines)
            // A tag the library does not have stays as given, and matches nothing.
            val none = rig.run("list", "--tag", "Unknown", "--ids").exits()
            assertEquals(emptyList(), none.lines)
            // A saved view's tags are spelled the same way.
            val view = SavedView(id = "v", name = "Open", filter = LibraryFilter(tagsNone = listOf("INVOICE")))
            val viewed =
                rig.runWrapped("list", "--view", "Open", "--ids", reads = { real ->
                    object : LibraryReads by real {
                        override suspend fun savedViews() = listOf(view)
                    }
                })
            assertEquals(listOf(letter), viewed.lines, viewed.toString())
        }
}
