package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.util.NpnJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.DeserializationStrategy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The commands end to end, in a process of their own over a real library (the app is closed). */
class CliCommandsTest {
    private fun <T> Ran.json(serializer: DeserializationStrategy<T>): T {
        assertEquals(0, code, toString())
        return NpnJson.Lenient.decodeFromString(serializer, out)
    }

    /** A library with two documents in it, imported by the command line itself. */
    private suspend fun CliRig.twoDocuments(): Pair<String, String> {
        allow(CliAccess.READ_WRITE)
        val bill = outside("bill.pdf", CliRig.pdf("Water bill for March"))
        val letter = outside("letter.pdf", CliRig.pdf("A letter from the dentist"))
        val imported =
            run(
                "import",
                bill.toString(),
                "--tag",
                "invoice",
                "--set",
                "correspondent=Acme",
                "--json",
            ).json(ResultsJson.serializer())
        val second = run("import", letter.toString(), "--json").json(ResultsJson.serializer())
        return checkNotNull(imported.results.single().id) to checkNotNull(second.results.single().id)
    }

    @Test
    fun offRefusesEveryLibraryCommandAndWritesNoSettings() =
        runBlocking {
            CliRig().use { rig ->
                val list = rig.run("list")
                assertEquals(Exit.DISABLED.code, list.code, list.toString())
                assertTrue("Settings > Security" in list.err)
                // Never saved by the app: the command line must not make the file either.
                assertFalse(Files.exists(rig.paths.settingsFile))

                val status = rig.run("status", "--json").json(StatusJson.serializer())
                assertEquals("OFF", status.access)
                assertNull(status.library)
                assertEquals(0, rig.run("skill").code)
                assertEquals("1.2.3\n", rig.run("version").out)
            }
        }

    @Test
    fun importsListsAndShowsDocuments() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()

                val listed = rig.run("list", "--json").json(DocumentsJson.serializer())
                assertEquals(setOf(bill, letter), listed.documents.map { it.id }.toSet())
                val shown = listed.documents.single { it.id == bill }
                assertEquals(listOf("invoice"), shown.tags)
                assertEquals("Acme", shown.fields["correspondent"])
                assertEquals(rig.library.resolve(checkNotNull(shown.path)).toString(), shown.absolutePath)

                val tagged = rig.run("list", "--tag", "invoice", "--ids")
                assertEquals(listOf(bill), tagged.out.lines().filter { it.isNotBlank() })
                val untagged = rig.run("list", "--untagged", "--ids")
                assertEquals(listOf(letter), untagged.out.lines().filter { it.isNotBlank() })
                val byField =
                    rig
                        .run(
                            "list",
                            "--field",
                            "correspondent=Acme",
                            "--json",
                        ).json(DocumentsJson.serializer())
                assertEquals(listOf(bill), byField.documents.map { it.id })

                val detail = rig.run("show", bill.take(10), "--text", "--json").json(ShowJson.serializer())
                assertEquals(bill, detail.document.id)
                // Imported while the app is closed: its text waits for the app's OCR queue.
                assertEquals("", detail.text)
                val text = rig.run("text", bill)
                assertEquals(Exit.FAILED.code, text.code)
                assertEquals(NO_TEXT_YET, text.err.trim())

                val tags = rig.run("tags", "--json").json(TagsJson.serializer())
                assertEquals(listOf("invoice" to 1), tags.tags.map { it.name to it.count })
                val fields = rig.run("fields", "--json").json(FieldsJson.serializer())
                assertTrue(fields.fields.any { it.key == "docDate" && it.type == "date" }, fields.toString())
                val values = rig.run("fields", "--values", "correspondent", "--json").json(ValuesJson.serializer())
                assertEquals(listOf("Acme"), values.values)
            }
        }

    @Test
    fun aDocumentIsNamedByAPrefixOfEightOrMoreDigits() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                assertEquals(Exit.NO_DOCUMENT.code, rig.run("show", bill.take(4)).code)
                assertEquals(Exit.NO_DOCUMENT.code, rig.run("show", "00000000").code)
                assertEquals(0, rig.run("show", bill.take(8)).code)
                val viaStdin = rig.run("path", "-", stdin = "$bill\n".toByteArray())
                assertEquals(0, viaStdin.code, viaStdin.toString())
                assertTrue(viaStdin.out.trim().endsWith(".pdf"), viaStdin.out)
            }
        }

    @Test
    fun exportCopiesTheBytesAndLeavesTheLibraryAlone() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                val before = rig.libraryState()
                val target = Files.createDirectories(rig.dir.resolve("out"))

                val copied = rig.run("export", bill, "--to", target.toString())
                assertEquals(0, copied.code, copied.toString())
                val file = Files.list(target).use { it.toList() }.single()
                assertEquals(bill, CliRig.sha256(Files.readAllBytes(file)))

                val piped = rig.run("export", bill, "-o", "-")
                assertEquals(bill, CliRig.sha256(piped.outBytes))
                // A second copy does not overwrite the first.
                assertEquals(Exit.FAILED.code, rig.run("export", bill, "--to", target.toString()).code)
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun writesChangeTheLibraryThroughItsFacets() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()

                assertEquals(0, rig.run("tag", "add", "todo", bill, letter).code)
                assertEquals(0, rig.run("tag", "remove", "invoice", bill).code)
                assertEquals(0, rig.run("set", letter, "docDate=2026-03-01", "correspondent=Dr. Smile").code)
                assertEquals(0, rig.run("mark", "reviewed", bill).code)
                assertEquals(0, rig.run("move", letter, "Health").code)

                val listed =
                    rig
                        .run("list", "--json")
                        .json(DocumentsJson.serializer())
                        .documents
                        .associateBy { it.id }
                assertEquals(listOf("todo"), listed.getValue(bill).tags)
                assertTrue(listed.getValue(bill).reviewed)
                assertEquals("2026-03-01", listed.getValue(letter).fields["docDate"])
                assertEquals("Dr. Smile", listed.getValue(letter).fields["correspondent"])
                assertTrue(
                    checkNotNull(listed.getValue(letter).path).startsWith("Health/"),
                    listed.getValue(letter).path,
                )

                assertEquals(0, rig.run("trash", letter).code)
                assertEquals(
                    listOf(bill),
                    rig
                        .run("list", "--ids")
                        .out
                        .lines()
                        .filter { it.isNotBlank() },
                )
                assertEquals(
                    listOf(letter),
                    rig
                        .run("list", "--trashed", "--ids")
                        .out
                        .lines()
                        .filter { it.isNotBlank() },
                )
                assertEquals(0, rig.run("restore", letter).code)
                assertEquals(2, rig.run("list", "--json").json(DocumentsJson.serializer()).total)
            }
        }

    @Test
    fun aValueThatDoesNotFitItsFieldIsRefusedBeforeAnythingIsWritten() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                val before = rig.libraryState()
                val wrong = rig.run("set", bill, "docDate=March", "notes=hello")
                assertEquals(Exit.USAGE.code, wrong.code, wrong.toString())
                val unknown = rig.run("set", bill, "colour=red")
                assertEquals(Exit.USAGE.code, unknown.code, unknown.toString())
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun aDryRunSaysWhatItWouldDoAndDoesNothing() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                val before = rig.libraryState()
                val dry =
                    rig
                        .run(
                            "tag",
                            "add",
                            "invoice",
                            bill,
                            letter,
                            "--dry-run",
                            "--json",
                        ).json(ResultsJson.serializer())
                assertTrue(dry.dryRun)
                assertEquals(
                    mapOf(bill to ResultJson.UNCHANGED, letter to ResultJson.WOULD),
                    dry.results.associate { it.item to it.outcome },
                )
                assertEquals(0, rig.run("trash", bill, "--dry-run").code)
                assertEquals(before, rig.libraryState())
                assertEquals(2, rig.run("list", "--json").json(DocumentsJson.serializer()).total)
            }
        }

    @Test
    fun importFromStdinAndADuplicate() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_WRITE)
                val bytes = CliRig.pdf("Scanned on another machine")
                val first =
                    rig
                        .run(
                            "import",
                            "--name",
                            "scan.pdf",
                            "-",
                            "--json",
                            stdin = bytes,
                        ).json(ResultsJson.serializer())
                assertEquals(ResultJson.DONE, first.results.single().outcome)
                assertEquals(CliRig.sha256(bytes), first.results.single().id)
                val again =
                    rig
                        .run(
                            "import",
                            "--name",
                            "again.pdf",
                            "-",
                            "--json",
                            stdin = bytes,
                        ).json(ResultsJson.serializer())
                assertEquals(ResultJson.DUPLICATE, again.results.single().outcome)
            }
        }

    @Test
    fun readOnlyRefusesEveryWriteCommandAndChangesNothing() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                rig.allow(CliAccess.READ_ONLY)
                val before = rig.libraryState()
                val writes = CommandCatalog.entries().filter { it.command is WriteCommand<*> }
                assertTrue(writes.size >= 9, writes.map { it.path }.toString())
                for (entry in writes) {
                    for (example in entry.command.examples) {
                        val argv = Examples.argv(example.args).map { if (it == EXAMPLE_ID) bill else it }
                        val ran = rig.run(*argv.toTypedArray())
                        assertEquals(Exit.NEEDS_WRITE.code, ran.code, "${example.args}\n$ran")
                    }
                }
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun noReadCommandChangesTheLibrary() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                rig.allow(CliAccess.READ_ONLY)
                val before = rig.libraryState()
                val out = Files.createDirectories(rig.dir.resolve("exports"))
                val reads = CommandCatalog.entries().filter { it.command is ReadCommand }
                assertTrue(reads.size >= 9, reads.map { it.path }.toString())
                for (entry in reads) {
                    for (example in entry.command.examples) {
                        val argv =
                            Examples.argv(example.args).map {
                                when (it) {
                                    EXAMPLE_ID -> bill
                                    "~/Desktop" -> out.toString()
                                    else -> it
                                }
                            }
                        val ran = rig.run(*argv.toTypedArray())
                        // The text waits for the app (see importsListsAndShowsDocuments).
                        val waiting = ran.code == Exit.FAILED.code && ran.err.trim() == NO_TEXT_YET
                        assertTrue(ran.code == 0 || waiting, "${example.args}\n$ran")
                    }
                }
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun aBulkChangeNeedsYes() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_WRITE)
                val ids =
                    (1..26).map { n ->
                        rig
                            .run(
                                "import",
                                "--name",
                                "n$n.pdf",
                                "-",
                                "--json",
                                stdin = CliRig.pdf("Page $n"),
                            ).json(ResultsJson.serializer())
                            .results
                            .single()
                            .id!!
                    }
                val refused = rig.run("tag", "add", "bulk", "-", stdin = ids.joinToString("\n").toByteArray())
                assertEquals(Exit.USAGE.code, refused.code, refused.toString())
                assertTrue("--yes" in refused.err)
                val done = rig.run("tag", "add", "bulk", "-", "--yes", stdin = ids.joinToString("\n").toByteArray())
                assertEquals(0, done.code, done.toString())
                assertEquals(26, rig.run("list", "--tag", "bulk", "--json").json(DocumentsJson.serializer()).total)
            }
        }

    @Test
    fun errorsAreJsonWithJson() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                val ran = rig.run("show", "deadbeefdeadbeef", "--json")
                assertEquals(Exit.NO_DOCUMENT.code, ran.code)
                val error = NpnJson.Lenient.decodeFromString(ErrorJson.serializer(), ran.err)
                assertEquals("NO_DOCUMENT", error.error.code)
            }
        }

    @Test
    fun aCommandGivesTheLockBackWhenItIsDone() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                assertTrue(SingleInstance.claim(rig.paths.lockFile, SingleInstance.Holder.APP) {})
                assertEquals(SingleInstance.Holder.APP, SingleInstance.holder(rig.paths.lockFile))
                SingleInstance.release()
            }
        }
}
