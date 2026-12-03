package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.util.NpnJson
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The commands end to end, in a process of their own over a real library (the app is closed). */
class CliCommandsTest {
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
                assertNull(detail.text)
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
    fun exportCopiesTheBytesAndLeavesTheLibraryAlone() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                val before = rig.libraryState()
                val target = Files.createDirectories(rig.dir.resolve("out"))

                val copied = rig.run("export", bill, "--dir", target.toString())
                assertEquals(0, copied.code, copied.toString())
                val file = Files.list(target).use { it.toList() }.single()
                assertEquals(bill, CliRig.sha256(Files.readAllBytes(file)))

                val piped = rig.run("export", bill, "-o", "-")
                assertEquals(bill, CliRig.sha256(piped.outBytes))
                // A second copy does not overwrite the first.
                assertEquals(Exit.FAILED.code, rig.run("export", bill, "--dir", target.toString()).code)
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun exportNeverWritesIntoTheLibrary() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                rig.allow(CliAccess.READ_ONLY)
                val before = rig.libraryState()
                val intoFolder = rig.run("export", bill, "--baked", "--dir", rig.library.toString())
                assertEquals(Exit.USAGE.code, intoFolder.code, intoFolder.toString())
                val intoFile = rig.run("export", bill, "-o", rig.library.resolve("copy.pdf").toString())
                assertEquals(Exit.USAGE.code, intoFile.code, intoFile.toString())
                // Through a link from outside it, too.
                val link = Files.createSymbolicLink(rig.dir.resolve("shortcut"), rig.library)
                val viaLink = rig.run("export", bill, "--dir", link.toString())
                assertEquals(Exit.USAGE.code, viaLink.code, viaLink.toString())
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun exportToAFolderCopiesWhatItCanAndSaysWhatItCouldNot() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                val target = Files.createDirectories(rig.dir.resolve("out"))
                val billName =
                    rig
                        .run("show", bill, "--json")
                        .json(ShowJson.serializer())
                        .document.fileName
                Files.writeString(target.resolve(billName), "already here")

                val ran = rig.run("export", bill, letter, "--dir", target.toString())
                assertEquals(Exit.PARTIAL.code, ran.code, ran.toString())
                assertEquals("already here", Files.readString(target.resolve(billName)))
                val copies =
                    Files.list(target).use { files ->
                        files.map { CliRig.sha256(Files.readAllBytes(it)) }.toList()
                    }
                assertTrue(letter in copies, copies.toString())
            }
        }

    @Test
    fun exportTakesIdsOnStdinWhileItWritesToStdout() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                val piped = rig.run("export", "-", "-o", "-", stdin = "$bill\n".toByteArray())
                assertEquals(0, piped.code, piped.toString())
                assertEquals(bill, CliRig.sha256(piped.outBytes))
            }
        }

    @Test
    fun usageErrorsAndTheVersionAreJsonWithJson() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                val wrong = rig.run("list", "--no-such-option", "--json")
                assertEquals(Exit.USAGE.code, wrong.code, wrong.toString())
                val error = NpnJson.Lenient.decodeFromString(ErrorJson.serializer(), wrong.err)
                assertEquals("USAGE", error.error.code)
                assertEquals(SCHEMA, error.schema)
                assertTrue("--no-such-option" in error.error.message, error.toString())

                assertEquals("1.2.3", rig.run("version", "--json").json(VersionJson.serializer()).version)
                // After "--" it is an argument, not the option.
                val plain = rig.run("search", "--", "--json")
                assertFalse(plain.out.trimStart().startsWith("{"), plain.toString())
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
    fun readOnlyRefusesEveryWriteCommandButItsDryRunAndChangesNothing() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                rig.allow(CliAccess.READ_ONLY)
                val before = rig.libraryState()
                val writes = CommandCatalog.entries().filter { it.command is WriteCommand<*> }
                assertTrue(writes.size >= 9, writes.map { it.path }.toString())
                for (entry in writes) {
                    for (example in entry.command.examples) {
                        val argv =
                            Examples
                                .argv(example.args)
                                .map { if (it == EXAMPLE_ID) bill else it }
                                .filter { it != "--dry-run" }
                        val ran = rig.run(*argv.toTypedArray())
                        assertEquals(Exit.NEEDS_WRITE.code, ran.code, "${example.args}\n$ran")
                        // The same command looked at: a dry run only reads, so the mode lets it run (an
                        // example's file that is not on this machine still fails it, as a usage error).
                        val dry = rig.run(*(argv + "--dry-run").toTypedArray())
                        assertNotEquals(Exit.NEEDS_WRITE.code, dry.code, "${example.args} --dry-run\n$dry")
                        assertTrue(dry.code == Exit.OK.code || dry.code == Exit.USAGE.code, dry.toString())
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
                val refused = rig.run("tag", "add", "bulk", "-", "--json", stdin = ids.joinToString("\n").toByteArray())
                // Not a usage error: the command line is right, and only asks to be confirmed.
                assertEquals(Exit.NEEDS_YES.code, refused.code, refused.toString())
                val error = NpnJson.Lenient.decodeFromString(ErrorJson.serializer(), refused.err)
                assertEquals("NEEDS_YES", error.error.code)
                assertTrue("--yes" in error.error.message, refused.toString())
                assertEquals(0, rig.run("list", "--tag", "bulk", "--json").json(DocumentsJson.serializer()).total)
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

    @Test
    fun exportToStdoutWritesNothingBeforeTheBytesAreChecked() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                // The bytes are streamed, and only then found not to be the document's own.
                val ran =
                    rig.runWrapped("export", bill, "-o", "-", reads = { real ->
                        object : LibraryReads by real {
                            override suspend fun streamDocument(
                                docId: String,
                                sink: (ByteArray, Int) -> Unit,
                            ): Boolean {
                                real.streamDocument(docId, sink)
                                return false
                            }
                        }
                    })
                assertEquals(Exit.FAILED.code, ran.code, ran.toString())
                assertEquals(0, ran.outBytes.size, ran.toString())
            }
        }

    @Test
    fun statusSaysWhyTheLibraryDoesNotOpen() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_ONLY)
                rig.library.toFile().deleteRecursively()
                val ran = rig.run("status", "--json")
                assertEquals(Exit.NO_LIBRARY.code, ran.code, ran.toString())
                val status = ran.parsed(StatusJson.serializer())
                assertEquals("READ_ONLY", status.access)
                assertTrue(checkNotNull(status.libraryError).isNotBlank(), status.toString())
            }
        }

    @Test
    fun theTrashListsItsDocumentsFields() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                assertEquals(0, rig.run("set", "docDate=2026-03-01", bill).code)
                assertEquals(0, rig.run("trash", bill).code)
                // A field the user defined shows too: DocumentFilterTest.theTrashShowsItsDocumentsFieldsAndTags.
                val trashed = rig.listed("--trashed").getValue(bill)
                assertEquals(mapOf("correspondent" to "Acme", "docDate" to "2026-03-01"), trashed.fields)
                assertEquals(listOf("invoice"), trashed.tags)
            }
        }

    @Test
    fun searchSaysWhenTheLimitCutItShort() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                assertEquals(0, rig.run("set", "notes=paperwork", bill, letter).code)
                val cut = rig.run("search", "paperwork", "--limit", "1", "--json").json(DocumentsJson.serializer())
                assertEquals(1, cut.documents.size, cut.toString())
                assertTrue(cut.truncated, cut.toString())
                assertNull(cut.total, cut.toString())
                val all = rig.run("search", "paperwork", "--limit", "0", "--json").json(DocumentsJson.serializer())
                assertEquals(2, all.documents.size, all.toString())
                assertFalse(all.truncated, all.toString())
                assertEquals(2, all.total)
            }
        }

    @Test
    fun aLimitOfZeroMeansAllEverywhere() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                assertEquals(0, rig.run("set", "docType=Bill", bill).code)
                assertEquals(0, rig.run("set", "docType=Letter", letter).code)
                val values =
                    rig
                        .run(
                            "fields",
                            "--values",
                            "docType",
                            "--limit",
                            "0",
                            "--json",
                        ).json(ValuesJson.serializer())
                assertEquals(setOf("Bill", "Letter"), values.values.toSet())
                assertEquals(
                    2,
                    rig
                        .run("list", "--limit", "0", "--json")
                        .json(DocumentsJson.serializer())
                        .documents.size,
                )
            }
        }

    @Test
    fun listPagesWithAnOffset() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                val first = rig.run("list", "--limit", "1", "--json").json(DocumentsJson.serializer())
                val second = rig.run("list", "--limit", "1", "--offset", "1", "--json").json(DocumentsJson.serializer())
                val past = rig.run("list", "--offset", "2", "--json").json(DocumentsJson.serializer())
                assertTrue(first.truncated)
                assertFalse(second.truncated)
                assertEquals(2, second.total)
                assertNotEquals(first.documents.single().id, second.documents.single().id)
                assertEquals(emptyList(), past.documents)
            }
        }

    @Test
    fun contradictoryOptionsAreAUsageError() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                assertEquals(Exit.USAGE.code, rig.run("list", "--reviewed", "--unreviewed").code)
                assertEquals(Exit.USAGE.code, rig.run("list", "--asc", "--desc").code)
            }
        }

    @Test
    fun pathReportsEachDocument() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                Files.delete(Path.of(rig.run("path", letter).out.trim()))
                assertEquals(0, rig.run("rescan").code)

                val ran = rig.run("path", letter, bill)
                assertEquals(Exit.PARTIAL.code, ran.code, ran.toString())
                assertEquals(1, ran.lines.size, ran.toString())
                assertTrue(ran.lines.single().endsWith(".pdf"), ran.toString())
                val json = rig.run("path", letter, bill, "--json").parsed(PathsJson.serializer())
                assertEquals(listOf(letter, bill), json.paths.map { it.id })
                assertNull(json.paths.first().path)
            }
        }

    @Test
    fun exportPrintsItsResultsWithJson() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                val out = Files.createDirectories(rig.dir.resolve("out"))
                val ran =
                    rig
                        .run(
                            "export",
                            bill,
                            letter,
                            "--dir",
                            out.toString(),
                            "--json",
                        ).json(ResultsJson.serializer())
                assertEquals(listOf(bill, letter), ran.results.map { it.id })
                assertTrue(ran.results.all { it.outcome == ResultJson.DONE }, ran.toString())
                assertEquals(2, Files.list(out).use { it.count() })
            }
        }

    @Test
    fun exportRefusesTheLibraryThroughARelativePathOrDotDot() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                Files.createDirectories(rig.dir.resolve("out"))
                val before = rig.libraryState()
                assertEquals(Exit.USAGE.code, rig.run("export", bill, "--dir", "library").code)
                assertEquals(Exit.USAGE.code, rig.run("export", bill, "--dir", "out/../library").code)
                assertEquals(Exit.USAGE.code, rig.run("export", bill, "-o", "out/../library/copy.pdf").code)
                assertEquals(Exit.USAGE.code, rig.run("export", bill, "-o", "copy.pdf", cwd = rig.library).code)
                assertEquals(before, rig.libraryState())
            }
        }

    @Test
    fun aSearchListsBestMatchFirstUnlessASortIsAskedFor() =
        runBlocking {
            CliRig().use { rig ->
                rig.allow(CliAccess.READ_WRITE)
                val diluted = rig.outside("aaa.pdf", CliRig.pdf("first"))
                val dense = rig.outside("bbb.pdf", CliRig.pdf("second"))
                val many = "zebra and a great many other words that dilute the match of this one note"
                assertEquals(0, rig.run("import", diluted.toString(), "--set", "notes=$many").code)
                assertEquals(0, rig.run("import", dense.toString(), "--set", "notes=zebra zebra zebra").code)

                suspend fun names(vararg options: String): List<String> =
                    rig
                        .run("list", "-q", "zebra", "--json", *options)
                        .json(DocumentsJson.serializer())
                        .documents
                        .map { it.fileName }

                assertEquals(listOf("bbb.pdf", "aaa.pdf"), names())
                assertEquals(listOf("aaa.pdf", "bbb.pdf"), names("--sort", "name"))
                assertEquals(listOf("bbb.pdf", "aaa.pdf"), names("--sort", "name", "--desc"))
                // Only the matches, sorted: a sort does not widen the search.
                assertEquals(listOf("aaa.pdf"), names("--sort", "name", "--limit", "1"))
                assertEquals(
                    emptyList(),
                    rig
                        .run(
                            "list",
                            "-q",
                            "nomatch",
                            "--sort",
                            "name",
                            "--json",
                        ).json(DocumentsJson.serializer())
                        .documents,
                )
            }
        }

    @Test
    fun anEmptyBoundOrValueIsAUsageError() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                for (option in listOf("--from", "--to", "--field")) {
                    val ran = rig.run("list", option, "docDate=")
                    assertEquals(Exit.USAGE.code, ran.code, "$option\n$ran")
                    assertTrue("$option docDate= has no value" in ran.err, ran.toString())
                }
            }
        }

    @Test
    fun theTrashIsListedWholeAndRefusesFiltersAndSorts() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, letter) = rig.twoDocuments()
                assertEquals(0, rig.run("trash", bill, letter).code)
                for (option in listOf(
                    listOf("--tag", "invoice"),
                    listOf("-q", "bill"),
                    listOf("--untagged"),
                    listOf("--view", "x"),
                    listOf("--sort", "name"),
                    listOf("--asc"),
                )) {
                    val ran = rig.run("list", "--trashed", *option.toTypedArray())
                    assertEquals(Exit.USAGE.code, ran.code, "$option\n$ran")
                    assertTrue(option.first() in ran.err, ran.toString())
                }
                // One option is named in the singular, two in the plural.
                assertTrue("--untagged does not go" in rig.run("list", "--trashed", "--untagged").err)
                assertTrue("--untagged, --asc do not go" in rig.run("list", "--trashed", "--untagged", "--asc").err)
                val paged = rig.run("list", "--trashed", "--limit", "1", "--offset", "1", "--ids")
                assertEquals(0, paged.code, paged.toString())
                assertEquals(1, paged.lines.size, paged.toString())
                assertEquals(setOf(bill, letter), rig.listed("--trashed").keys)
            }
        }
}
