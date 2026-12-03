package dev.npn.cli

import dev.npn.core.app.LibraryFilter
import dev.npn.core.app.SavedView
import dev.npn.core.index.MetadataWriteBlocked
import dev.npn.core.index.WriteBlock
import kotlinx.coroutines.runBlocking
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

    @Test
    fun tagRemoveTakesOffEachDocumentsOwnSpelling() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                // Spelled another way on the letter, as another device may have written it.
                rig.withLibrary { it.addTag(listOf(letter), "Invoice") }

                val removed = rig.run("tag", "remove", "INVOICE", bill, letter, "--json").json(ResultsJson.serializer())
                assertEquals(mapOf(bill to ResultJson.DONE, letter to ResultJson.DONE), removed.outcomes())
                val listed = rig.listed()
                assertEquals(emptyList(), listed.getValue(bill).tags)
                assertEquals(emptyList(), listed.getValue(letter).tags)
            }
        }

    @Test
    fun tagAddKeepsTheLibrarysSpellingOfATag() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                val added = rig.run("tag", "add", "INVOICE", bill, letter, "--json").json(ResultsJson.serializer())
                assertEquals(mapOf(bill to ResultJson.UNCHANGED, letter to ResultJson.DONE), added.outcomes())
                assertEquals(listOf("invoice"), rig.listed().getValue(letter).tags)
                val tags = rig.run("tags", "--json").json(TagsJson.serializer())
                assertEquals(listOf("invoice" to 2), tags.tags.map { it.name to it.count })
            }
        }

    @Test
    fun fillOnlyPlansAndReportsOnlyTheFieldsADocumentLacks() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                val before = rig.libraryState()
                val dry =
                    rig
                        .run(
                            "set",
                            "correspondent=Other",
                            "docDate=2026-01-01",
                            bill,
                            letter,
                            "--fill-only",
                            "--dry-run",
                            "--json",
                        ).json(ResultsJson.serializer())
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
                        ).json(ResultsJson.serializer())
                assertEquals(mapOf(bill to ResultJson.UNCHANGED), nothing.outcomes())
                assertEquals(before, rig.libraryState())

                val unchanged =
                    rig
                        .run(
                            "set",
                            "correspondent=Other",
                            bill,
                            "--fill-only",
                            "--json",
                        ).json(ResultsJson.serializer())
                assertEquals(mapOf(bill to ResultJson.UNCHANGED), unchanged.outcomes())
                val filled =
                    rig
                        .run("set", "correspondent=Other", "docDate=2026-01-01", bill, letter, "--fill-only", "--json")
                        .json(ResultsJson.serializer())
                assertEquals(mapOf(bill to ResultJson.DONE, letter to ResultJson.DONE), filled.outcomes())
                assertFalse("correspondent" in filled.detail(bill), filled.toString())
                val listed = rig.listed()
                assertEquals(mapOf("correspondent" to "Acme", "docDate" to "2026-01-01"), listed.getValue(bill).fields)
                assertEquals(
                    mapOf("correspondent" to "Other", "docDate" to "2026-01-01"),
                    listed.getValue(letter).fields,
                )
            }
        }

    @Test
    fun fillOnlyRefusesAClear() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                val before = rig.libraryState()
                // --fill-only never clears: a clear with it is a mistake, not a document that has its fields.
                for (dryRun in listOf(emptyList(), listOf("--dry-run"))) {
                    val ran =
                        rig.run(
                            "set",
                            "notes=",
                            "docDate=2026-01-01",
                            letter,
                            "--fill-only",
                            *dryRun.toTypedArray(),
                        )
                    assertEquals(Exit.USAGE.code, ran.code, ran.toString())
                    assertTrue("notes=" in ran.err, ran.toString())
                }
                assertEquals(before, rig.libraryState())
                assertEquals(mapOf("correspondent" to "Acme"), rig.listed().getValue(bill).fields)
            }
        }

    @Test
    fun setOfAValueADocumentHasAlreadyIsUnchangedAndWritesNothing() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()

                suspend fun history(id: String) =
                    rig
                        .run("show", id, "--history", "--json")
                        .json(ShowJson.serializer())
                        .history
                        .orEmpty()
                val before = history(bill)

                val again =
                    rig
                        .run(
                            "set",
                            "correspondent=Acme",
                            "notes=",
                            bill,
                            letter,
                            "--json",
                        ).json(ResultsJson.serializer())
                assertEquals(mapOf(bill to ResultJson.UNCHANGED, letter to ResultJson.DONE), again.outcomes())
                assertEquals("is so already", again.detail(bill))
                assertEquals(before, history(bill))
                // Only what changes is written, and said: the letter had no notes to clear.
                assertEquals("correspondent = Acme", again.detail(letter))
                assertEquals(1, history(letter).count { "field" in it.change }, history(letter).toString())

                // Of several fields, the ones it has are left out.
                val partly = rig.run("set", "correspondent=Acme", "docDate=2026-02-01", bill, "--dry-run", "--json")
                assertEquals("docDate = 2026-02-01", partly.json(ResultsJson.serializer()).detail(bill))
            }
        }

    @Test
    fun renameToABlankNameIsAUsageError() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                val before = rig.libraryState()
                for (blank in listOf("", "   ")) {
                    val ran = rig.run("rename", bill, blank, "--json")
                    assertEquals(Exit.USAGE.code, ran.code, ran.toString())
                }
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun aDocumentGivenTwiceIsOneItem() =
        runBlocking {
            CliRig().use { rig ->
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
                assertEquals(1, dry.json(ResultsJson.serializer()).results.size, dry.toString())
                val out = Files.createDirectories(rig.dir.resolve("out"))
                val exported = rig.run("export", bill, bill.take(9), "--dir", out.toString())
                assertEquals(0, exported.code, exported.toString())
                assertEquals(1, Files.list(out).use { it.count() })
            }
        }

    @Test
    fun aTrashedDocumentsMetadataIsLeftAsItIs() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                assertEquals(0, rig.run("trash", bill).code)
                val before = rig.run("show", bill, "--json").json(ShowJson.serializer()).document
                for (
                argv in listOf(
                    listOf("tag", "add", "todo", bill, letter),
                    listOf("tag", "remove", "invoice", bill, letter),
                    listOf("mark", "reviewed", bill, letter),
                    listOf("set", "notes=hello", bill, letter),
                )
                ) {
                    val ran = rig.run(*(argv + "--json").toTypedArray()).parsed(ResultsJson.serializer())
                    val trashed = ran.results.single { (it.id ?: it.item) == bill }
                    assertEquals(ResultJson.UNCHANGED, trashed.outcome, "$argv: $ran")
                    assertEquals("in the trash", trashed.detail, "$argv: $ran")
                }
                assertEquals(before, rig.run("show", bill, "--json").json(ShowJson.serializer()).document)
            }
        }

    @Test
    fun anItemTheLibraryRefusedEndsTheCommandWithEight() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                val third =
                    checkNotNull(
                        rig
                            .run("import", "--name", "third.pdf", "-", "--json", stdin = CliRig.pdf("A third one"))
                            .json(ResultsJson.serializer())
                            .results
                            .single()
                            .id,
                    )
                // The library refuses changes from the second document on.
                val ran =
                    rig.runWrapped("trash", bill, letter, third, "--json", writes = { real ->
                        object : LibraryWrites by real {
                            override suspend fun trash(docId: String): Boolean =
                                if (docId ==
                                    bill
                                ) {
                                    real.trash(docId)
                                } else {
                                    throw MetadataWriteBlocked(WriteBlock.entries.first(), "refused")
                                }
                        }
                    })
                assertEquals(Exit.WRITE_BLOCKED.code, ran.code, ran.toString())
                val results = ran.parsed(ResultsJson.serializer())
                assertEquals(
                    mapOf(bill to ResultJson.DONE, letter to ResultJson.FAILED, third to ResultJson.FAILED),
                    results.outcomes(),
                )
                assertTrue(results.detail(third).startsWith("not tried"), results.toString())
            }
        }

    @Test
    fun onceTheLibraryRefusesOneChangeTheChangesAfterAreNotTried() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                val refusing = { real: LibraryWrites ->
                    object : LibraryWrites by real {
                        override suspend fun applyEdits(
                            docIds: List<String>,
                            addTags: List<String>,
                            fields: Map<String, String?>,
                            fillOnly: Boolean,
                        ): Unit = throw MetadataWriteBlocked(WriteBlock.entries.first(), "refused")
                    }
                }
                // Two changes, each its own transaction: the bill has the correspondent, so it gets only the notes.
                val set =
                    rig.runWrapped("set", "correspondent=Acme", "notes=x", bill, letter, "--json", writes = refusing)
                assertEquals(Exit.WRITE_BLOCKED.code, set.code, set.toString())
                val results = set.parsed(ResultsJson.serializer())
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
                assertEquals(Exit.WRITE_BLOCKED.code, imported.code, imported.toString())
                val outcomes = imported.parsed(ResultsJson.serializer()).results
                assertEquals(listOf(ResultJson.FAILED, ResultJson.FAILED), outcomes.map { it.outcome })
                assertTrue(outcomes[0].detail.orEmpty().startsWith("imported as"), imported.toString())
                assertTrue(outcomes[1].detail.orEmpty().startsWith("not tried"), imported.toString())
            }
        }

    @Test
    fun importOfADuplicateSaysItsTagsAndFieldsWereNotSet() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                val again = rig.run("import", rig.dir.resolve("bill.pdf").toString(), "--tag", "todo", "--json")
                val result = again.json(ResultsJson.serializer()).results.single()
                assertEquals(ResultJson.DUPLICATE, result.outcome)
                assertTrue(
                    result.detail.orEmpty().let { "not" in it && "tags" in it },
                    result.toString(),
                )
            }
        }

    @Test
    fun aDryRunOfAnImportFromStdinLeavesNoTemporaryFile() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(dev.npn.core.settings.CliAccess.READ_ONLY)
                // Bytes no other test has, so a copy of them is this run's own.
                val bytes = CliRig.pdf("Dry run ${System.nanoTime()}")
                val dry = rig.run("import", "--name", "scan.pdf", "-", "--dry-run", "--json", stdin = bytes)
                assertEquals(
                    ResultJson.WOULD,
                    dry
                        .json(ResultsJson.serializer())
                        .results
                        .single()
                        .outcome,
                )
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
        }

    @Test
    fun restoreOnALibraryThatRefusesChangesEndsWithEight() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                assertEquals(0, rig.run("trash", bill, letter).code)
                val ran =
                    rig.runWrapped("restore", bill, letter, "--json", writes = { real ->
                        object : LibraryWrites by real {
                            override suspend fun restore(docId: String): Unit =
                                throw MetadataWriteBlocked(WriteBlock.entries.first(), "refused")
                        }
                    })
                assertEquals(Exit.WRITE_BLOCKED.code, ran.code, ran.toString())
                val results = ran.parsed(ResultsJson.serializer())
                assertEquals(mapOf(bill to ResultJson.FAILED, letter to ResultJson.FAILED), results.outcomes())
                assertTrue(results.detail(letter).startsWith("not tried"), results.toString())
                assertEquals(setOf(bill, letter), rig.listed("--trashed").keys)
            }
        }

    @Test
    fun restoreSaysWhichDocumentsCameBack() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                assertEquals(0, rig.run("trash", bill, letter).code)
                // The letter is not restored, as when its file is gone from the trash.
                val partial =
                    rig.runWrapped("restore", bill, letter, "--json", writes = { real ->
                        object : LibraryWrites by real {
                            override suspend fun restore(docId: String) {
                                if (docId == bill) real.restore(docId)
                            }
                        }
                    })
                assertEquals(Exit.PARTIAL.code, partial.code, partial.toString())
                assertEquals(
                    mapOf(bill to ResultJson.DONE, letter to ResultJson.FAILED),
                    partial.parsed(ResultsJson.serializer()).outcomes(),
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
                assertEquals(Exit.FAILED.code, vanished.code, vanished.toString())
                assertEquals(
                    ResultJson.FAILED,
                    vanished
                        .parsed(ResultsJson.serializer())
                        .results
                        .single()
                        .outcome,
                )
            }
        }

    @Test
    fun aTagFilterNamesTheTagAsTheLibrarySpellsItAsTagAddDoes() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                assertEquals(listOf(bill), rig.run("list", "--tag", "Invoice", "--ids").lines)
                assertEquals(listOf(bill), rig.run("list", "--any-tag", "INVOICE", "--ids").lines)
                // What `list --not-tag Invoice --ids | tag add todo -` tags: never a document tagged invoice.
                assertEquals(listOf(letter), rig.run("list", "--not-tag", "Invoice", "--ids").lines)
                // A tag the library does not have stays as given, and matches nothing.
                val none = rig.run("list", "--tag", "Unknown", "--ids")
                assertEquals(0, none.code, none.toString())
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
}
