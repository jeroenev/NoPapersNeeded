package dev.npn.cli

import dev.npn.core.settings.CliAccess
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The commands end to end over a real library, opened in the test's process ([DirectHost]). */
class CliCommandsTest {
    @Test
    fun offRefusesEveryLibraryCommandAndWritesNoSettings() =
        rigTest { rig ->
            val list = rig.run("list").exits(Exit.DISABLED)
            assertTrue("Settings > Security" in list.err)
            // Never saved by the app: the command line must not make the file either.
            assertFalse(Files.exists(rig.paths.settingsFile))

            val status = rig.run("status", "--json").status()
            assertEquals("OFF", status.access)
            assertNull(status.library)
            rig.run("skill").exits()
            assertEquals("1.2.3\n", rig.run("version").out)
        }

    @Test
    fun importsListsAndShowsDocuments() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()

            val listed = rig.listed()
            assertEquals(setOf(bill, letter), listed.keys)
            val shown = listed.getValue(bill)
            assertEquals(listOf("invoice"), shown.tags)
            assertEquals("Acme", shown.fields["correspondent"])
            assertEquals(rig.library.resolve(checkNotNull(shown.path)).toString(), shown.absolutePath)

            assertEquals(listOf(bill), rig.run("list", "--tag", "invoice", "--ids").lines)
            assertEquals(listOf(letter), rig.run("list", "--untagged", "--ids").lines)
            assertEquals(setOf(bill), rig.listed("--field", "correspondent=Acme").keys)

            val detail = rig.run("show", bill.take(10), "--text", "--json").json(ShowJson.serializer())
            assertEquals(bill, detail.document.id)
            // Imported while the app is closed: its text waits for the app's OCR queue.
            assertNull(detail.text)
            val text = rig.run("text", bill).exits(Exit.FAILED)
            assertEquals(NO_TEXT_YET, text.err.trim())

            val tags = rig.run("tags", "--json").json(TagsJson.serializer())
            assertEquals(listOf("invoice" to 1), tags.tags.map { it.name to it.count })
            val fields = rig.run("fields", "--json").json(FieldsJson.serializer())
            assertTrue(fields.fields.any { it.key == "docDate" && it.type == "date" }, fields.toString())
            val values = rig.run("fields", "--values", "correspondent", "--json").json(ValuesJson.serializer())
            assertEquals(listOf("Acme"), values.values)
        }

    @Test
    fun exportCopiesTheBytesAndLeavesTheLibraryAlone() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val before = rig.libraryState()
            val target = Files.createDirectories(rig.dir.resolve("out"))

            rig.run("export", bill, "--dir", target.toString()).exits()
            val file = Files.list(target).use { it.toList() }.single()
            assertEquals(bill, CliRig.sha256(Files.readAllBytes(file)))

            val piped = rig.run("export", bill, "-o", "-")
            assertEquals(bill, CliRig.sha256(piped.outBytes))
            // A second copy does not overwrite the first.
            rig.run("export", bill, "--dir", target.toString()).exits(Exit.FAILED)
            assertEquals(before, rig.libraryState())
        }

    /** A baked copy carries the document's id, into a file and through a pipe alike. */
    @Test
    fun exportBakedCopiesCarryTheMetadata() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val before = rig.libraryState()
            val target = rig.dir.resolve("baked.pdf")

            rig.run("export", bill, "--baked", "-o", target.toString()).exits()
            val piped = rig.run("export", bill, "--baked", "-o", "-").exits().outBytes

            for (copy in listOf(Files.readAllBytes(target), piped)) {
                assertTrue(bill in copy.toString(Charsets.ISO_8859_1), "the copy does not carry $bill")
            }
            assertEquals(before, rig.libraryState())
        }

    @Test
    fun exportNeverWritesIntoTheLibrary() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            rig.allow(CliAccess.READ_ONLY)
            val before = rig.libraryState()
            rig.run("export", bill, "--baked", "--dir", rig.library.toString()).exits(Exit.USAGE)
            rig.run("export", bill, "-o", rig.library.resolve("copy.pdf").toString()).exits(Exit.USAGE)
            // Through a link from outside it, too.
            val link = Files.createSymbolicLink(rig.dir.resolve("shortcut"), rig.library)
            rig.run("export", bill, "--dir", link.toString()).exits(Exit.USAGE)
            assertEquals(before, rig.libraryState())
        }

    @Test
    fun exportToAFolderCopiesWhatItCanAndSaysWhatItCouldNot() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val target = Files.createDirectories(rig.dir.resolve("out"))
            val billName =
                rig
                    .run("show", bill, "--json")
                    .json(ShowJson.serializer())
                    .document.fileName
            Files.writeString(target.resolve(billName), "already here")

            rig.run("export", bill, letter, "--dir", target.toString()).exits(Exit.PARTIAL)
            assertEquals("already here", Files.readString(target.resolve(billName)))
            val copies =
                Files.list(target).use { files ->
                    files.map { CliRig.sha256(Files.readAllBytes(it)) }.toList()
                }
            assertTrue(letter in copies, copies.toString())
        }

    @Test
    fun exportTakesIdsOnStdinWhileItWritesToStdout() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val piped = rig.run("export", "-", "-o", "-", stdin = "$bill\n".toByteArray()).exits()
            assertEquals(bill, CliRig.sha256(piped.outBytes))
        }

    @Test
    fun errorsAndTheVersionAreJsonWithJson() =
        rigTest { rig ->
            rig.allow(CliAccess.READ_ONLY)
            val error = rig.run("list", "--no-such-option", "--json").error(Exit.USAGE)
            assertEquals(SCHEMA, error.schema)
            assertTrue("--no-such-option" in error.error.message, error.toString())
            rig.run("show", "deadbeefdeadbeef", "--json").error(Exit.NO_DOCUMENT)

            assertEquals("1.2.3", rig.run("version", "--json").json(VersionJson.serializer()).version)
            // After "--" it is an argument, not the option.
            val plain = rig.run("search", "--", "--json")
            assertFalse(plain.out.trimStart().startsWith("{"), plain.toString())
        }

    @Test
    fun writesChangeTheLibraryThroughItsFacets() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()

            rig.run("tag", "add", "todo", bill, letter).exits()
            rig.run("tag", "remove", "invoice", bill).exits()
            rig.run("set", letter, "docDate=2026-03-01", "correspondent=Dr. Smile").exits()
            rig.run("mark", "reviewed", bill).exits()
            rig.run("move", letter, "Health").exits()

            val listed = rig.listed()
            assertEquals(listOf("todo"), listed.getValue(bill).tags)
            assertTrue(listed.getValue(bill).reviewed)
            assertEquals("2026-03-01", listed.getValue(letter).fields["docDate"])
            assertEquals("Dr. Smile", listed.getValue(letter).fields["correspondent"])
            assertTrue(
                checkNotNull(listed.getValue(letter).path).startsWith("Health/"),
                listed.getValue(letter).path,
            )

            rig.run("trash", letter).exits()
            assertEquals(listOf(bill), rig.run("list", "--ids").lines)
            assertEquals(listOf(letter), rig.run("list", "--trashed", "--ids").lines)
            rig.run("restore", letter).exits()
            assertEquals(2, rig.run("list", "--json").documents().total)
        }

    @Test
    fun aValueThatDoesNotFitItsFieldIsRefusedBeforeAnythingIsWritten() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val before = rig.libraryState()
            rig.run("set", bill, "docDate=March", "notes=hello").exits(Exit.USAGE)
            rig.run("set", bill, "colour=red").exits(Exit.USAGE)
            assertEquals(before, rig.libraryState())
        }

    @Test
    fun aDryRunSaysWhatItWouldDoAndDoesNothing() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val before = rig.libraryState()
            val dry = rig.run("tag", "add", "invoice", bill, letter, "--dry-run", "--json").results()
            assertTrue(dry.dryRun)
            assertEquals(
                mapOf(bill to ResultJson.UNCHANGED, letter to ResultJson.WOULD),
                dry.results.associate { it.item to it.outcome },
            )
            rig.run("trash", bill, "--dry-run").exits()
            assertEquals(before, rig.libraryState())
            assertEquals(2, rig.run("list", "--json").documents().total)
        }

    @Test
    fun importFromStdinAndADuplicate() =
        rigTest { rig ->
            rig.allow(CliAccess.READ_WRITE)
            val bytes = CliRig.pdf("Scanned on another machine")
            val first = rig.importStdin("scan.pdf", bytes).results()
            assertEquals(ResultJson.DONE, first.results.single().outcome)
            assertEquals(CliRig.sha256(bytes), first.results.single().id)
            val again = rig.importStdin("again.pdf", bytes).results()
            assertEquals(ResultJson.DUPLICATE, again.results.single().outcome)
        }

    @Test
    fun readOnlyRefusesEveryWriteCommandButItsDryRunAndChangesNothing() =
        rigTest { rig ->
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
                    rig.run(*argv.toTypedArray()).exits(Exit.NEEDS_WRITE, example.args)
                    // The same command looked at: a dry run only reads, so the mode lets it run (an
                    // example's file that is not on this machine still fails it, as a usage error).
                    val dry = rig.run(*(argv + "--dry-run").toTypedArray())
                    assertNotEquals(Exit.NEEDS_WRITE.code, dry.code, "${example.args} --dry-run\n$dry")
                    assertTrue(dry.code == Exit.OK.code || dry.code == Exit.USAGE.code, dry.toString())
                }
            }
            assertEquals(before, rig.libraryState())
        }

    @Test
    fun noReadCommandChangesTheLibrary() =
        rigTest { rig ->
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

    @Test
    fun aBulkChangeNeedsYes() =
        rigTest { rig ->
            rig.allow(CliAccess.READ_WRITE)
            val ids =
                (1..26).map { n ->
                    rig
                        .importStdin("n$n.pdf", CliRig.pdf("Page $n"))
                        .results()
                        .results
                        .single()
                        .id!!
                }
            val refused = rig.run("tag", "add", "bulk", "-", "--json", stdin = ids.joinToString("\n").toByteArray())
            // Not a usage error: the command line is right, and only asks to be confirmed.
            val error = refused.error(Exit.NEEDS_YES)
            assertTrue("--yes" in error.error.message, refused.toString())
            assertEquals(0, rig.run("list", "--tag", "bulk", "--json").documents().total)
            rig.run("tag", "add", "bulk", "-", "--yes", stdin = ids.joinToString("\n").toByteArray()).exits()
            assertEquals(26, rig.run("list", "--tag", "bulk", "--json").documents().total)
        }

    @Test
    fun exportToStdoutWritesNothingBeforeTheBytesAreChecked() =
        rigTest { rig ->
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
            ran.exits(Exit.FAILED)
            assertEquals(0, ran.outBytes.size, ran.toString())
        }

    @Test
    fun statusSaysWhyTheLibraryDoesNotOpen() =
        rigTest { rig ->
            rig.allow(CliAccess.READ_ONLY)
            rig.library.toFile().deleteRecursively()
            val status = rig.run("status", "--json").exits(Exit.NO_LIBRARY).parsed(StatusJson.serializer())
            assertEquals("READ_ONLY", status.access)
            assertTrue(checkNotNull(status.libraryError).isNotBlank(), status.toString())
        }

    @Test
    fun theTrashListsItsDocumentsFields() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            rig.run("set", "docDate=2026-03-01", bill).exits()
            rig.run("trash", bill).exits()
            // A field the user defined shows too: DocumentFilterTest.theTrashShowsItsDocumentsFieldsAndTags.
            val trashed = rig.listed("--trashed").getValue(bill)
            assertEquals(mapOf("correspondent" to "Acme", "docDate" to "2026-03-01"), trashed.fields)
            assertEquals(listOf("invoice"), trashed.tags)
        }

    @Test
    fun searchSaysWhenTheLimitCutItShort() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            rig.run("set", "notes=paperwork", bill, letter).exits()
            val cut = rig.run("search", "paperwork", "--limit", "1", "--json").documents()
            assertEquals(1, cut.documents.size, cut.toString())
            assertTrue(cut.truncated, cut.toString())
            assertNull(cut.total, cut.toString())
            val all = rig.run("search", "paperwork", "--limit", "0", "--json").documents()
            assertEquals(2, all.documents.size, all.toString())
            assertFalse(all.truncated, all.toString())
            assertEquals(2, all.total)
            // The largest limit there is: every match, not none.
            val most = rig.run("search", "paperwork", "--limit", "${Int.MAX_VALUE}", "--json")
            assertEquals(all, most.documents(), most.toString())
        }

    @Test
    fun aLimitOfZeroMeansAllEverywhere() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            rig.run("set", "docType=Bill", bill).exits()
            rig.run("set", "docType=Letter", letter).exits()
            val values =
                rig.run("fields", "--values", "docType", "--limit", "0", "--json").json(ValuesJson.serializer())
            assertEquals(setOf("Bill", "Letter"), values.values.toSet())
            assertEquals(2, rig.listed("--limit", "0").size)
        }

    @Test
    fun listPagesWithAnOffset() =
        rigTest { rig ->
            rig.twoDocuments()
            val first = rig.run("list", "--limit", "1", "--json").documents()
            val second = rig.run("list", "--limit", "1", "--offset", "1", "--json").documents()
            val past = rig.run("list", "--offset", "2", "--json").documents()
            assertTrue(first.truncated)
            assertFalse(second.truncated)
            assertEquals(2, second.total)
            assertNotEquals(first.documents.single().id, second.documents.single().id)
            assertEquals(emptyList(), past.documents)
        }

    @Test
    fun contradictoryOptionsAreAUsageError() =
        rigTest { rig ->
            rig.twoDocuments()
            rig.run("list", "--reviewed", "--unreviewed").exits(Exit.USAGE)
            rig.run("list", "--asc", "--desc").exits(Exit.USAGE)
        }

    @Test
    fun pathReportsEachDocument() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            Files.delete(Path.of(rig.run("path", letter).out.trim()))
            rig.run("rescan").exits()

            val ran = rig.run("path", letter, bill).exits(Exit.PARTIAL)
            assertEquals(1, ran.lines.size, ran.toString())
            assertTrue(ran.lines.single().endsWith(".pdf"), ran.toString())
            val json = rig.run("path", letter, bill, "--json").parsed(PathsJson.serializer())
            assertEquals(listOf(letter, bill), json.paths.map { it.id })
            assertNull(json.paths.first().path)
        }

    @Test
    fun exportPrintsItsResultsWithJson() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val out = Files.createDirectories(rig.dir.resolve("out"))
            val ran = rig.run("export", bill, letter, "--dir", out.toString(), "--json").results()
            assertEquals(listOf(bill, letter), ran.results.map { it.id })
            assertTrue(ran.results.all { it.outcome == ResultJson.DONE }, ran.toString())
            assertEquals(2, Files.list(out).use { it.count() })
        }

    @Test
    fun exportRefusesTheLibraryThroughARelativePathOrDotDot() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            Files.createDirectories(rig.dir.resolve("out"))
            val before = rig.libraryState()
            rig.run("export", bill, "--dir", "library").exits(Exit.USAGE)
            rig.run("export", bill, "--dir", "out/../library").exits(Exit.USAGE)
            rig.run("export", bill, "-o", "out/../library/copy.pdf").exits(Exit.USAGE)
            rig.run("export", bill, "-o", "copy.pdf", cwd = rig.library).exits(Exit.USAGE)
            assertEquals(before, rig.libraryState())
        }

    @Test
    fun aSearchListsBestMatchFirstUnlessASortIsAskedFor() =
        rigTest { rig ->
            rig.allow(CliAccess.READ_WRITE)
            val diluted = rig.outside("aaa.pdf", CliRig.pdf("first"))
            val dense = rig.outside("bbb.pdf", CliRig.pdf("second"))
            val many = "zebra and a great many other words that dilute the match of this one note"
            rig.run("import", diluted.toString(), "--set", "notes=$many").exits()
            rig.run("import", dense.toString(), "--set", "notes=zebra zebra zebra").exits()

            suspend fun names(
                query: String,
                vararg options: String,
            ): List<String> =
                rig
                    .run("list", "-q", query, "--json", *options)
                    .documents()
                    .documents
                    .map { it.fileName }

            assertEquals(listOf("bbb.pdf", "aaa.pdf"), names("zebra"))
            assertEquals(listOf("aaa.pdf", "bbb.pdf"), names("zebra", "--sort", "name"))
            assertEquals(listOf("bbb.pdf", "aaa.pdf"), names("zebra", "--sort", "name", "--desc"))
            // Only the matches, sorted: a sort does not widen the search.
            assertEquals(listOf("aaa.pdf"), names("zebra", "--sort", "name", "--limit", "1"))
            assertEquals(emptyList(), names("nomatch", "--sort", "name"))
        }

    @Test
    fun anEmptyBoundOrValueIsAUsageError() =
        rigTest { rig ->
            rig.twoDocuments()
            for (option in listOf("--from", "--to", "--field")) {
                val ran = rig.run("list", option, "docDate=").exits(Exit.USAGE, option)
                assertTrue("$option docDate= has no value" in ran.err, ran.toString())
            }
        }

    @Test
    fun theTrashIsListedWholeAndRefusesFiltersAndSorts() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            rig.run("trash", bill, letter).exits()
            for (option in listOf(
                listOf("--tag", "invoice"),
                listOf("-q", "bill"),
                listOf("--untagged"),
                listOf("--view", "x"),
                listOf("--sort", "name"),
                listOf("--asc"),
            )) {
                val ran = rig.run("list", "--trashed", *option.toTypedArray()).exits(Exit.USAGE, option)
                assertTrue(option.first() in ran.err, ran.toString())
            }
            // One option is named in the singular, two in the plural.
            assertTrue("--untagged does not go" in rig.run("list", "--trashed", "--untagged").err)
            assertTrue("--untagged, --asc do not go" in rig.run("list", "--trashed", "--untagged", "--asc").err)
            val paged = rig.run("list", "--trashed", "--limit", "1", "--offset", "1", "--ids").exits()
            assertEquals(1, paged.lines.size, paged.toString())
            assertEquals(setOf(bill, letter), rig.listed("--trashed").keys)
        }
}
