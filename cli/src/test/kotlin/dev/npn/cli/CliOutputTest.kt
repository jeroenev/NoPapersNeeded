package dev.npn.cli

import dev.npn.core.settings.CliAccess
import dev.npn.core.util.NpnJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the commands print: `--json`'s wire format for the library's own types, which core's types do
 * not decide, and nothing beside it; and text that a document's content cannot turn into terminal control.
 */
class CliOutputTest {
    @Test
    fun everyEnumOnTheWireHasAFixedName() {
        // Schema 1's words: renaming a constant, in core or here, must not change what a script reads.
        assertEquals(
            mapOf(
                "NONE" to "NONE",
                "PENDING" to "PENDING",
                "DONE" to "DONE",
                "FAILED" to "FAILED",
                "ADOPTED" to "ADOPTED",
            ),
            dev.npn.core.ocr.OcrState.entries
                .associate { it.name to it.wire },
        )
        assertEquals(
            mapOf("THIS_DEVICE" to "THIS_DEVICE", "ANOTHER_DEVICE" to "ANOTHER_DEVICE", "UNKNOWN" to "UNKNOWN"),
            dev.npn.core.app.HistoryOrigin.entries
                .associate { it.name to it.wire },
        )
        assertEquals(
            mapOf(
                "NEWER_FORMAT" to "NEWER_FORMAT",
                "JOURNAL_DAMAGED" to "JOURNAL_DAMAGED",
                "RECONCILE_FAILED" to "RECONCILE_FAILED",
            ),
            dev.npn.core.index.WriteBlock.entries
                .associate { it.name to it.wire },
        )
        assertEquals(
            mapOf("OFF" to "OFF", "READ_ONLY" to "READ_ONLY", "READ_WRITE" to "READ_WRITE"),
            CliAccess.entries.associate { it.name to it.wire },
        )
        assertEquals(
            mapOf("APP" to "APP", "HEADLESS" to "HEADLESS", "COMMAND" to "COMMAND"),
            Host.entries.associate { it.name to it.wire },
        )
        assertEquals(
            mapOf(
                0 to "OK",
                1 to "FAILED",
                2 to "USAGE",
                3 to "DISABLED",
                4 to "NEEDS_WRITE",
                5 to "NO_LIBRARY",
                6 to "NO_DOCUMENT",
                7 to "PARTIAL",
                8 to "WRITE_BLOCKED",
                9 to "APP_RUNNING",
                10 to "BUSY",
                11 to "NEEDS_YES",
                141 to "BROKEN_PIPE",
            ),
            Exit.entries.associate { it.code to it.wire },
        )
    }

    @Test
    fun aViewIsPrintedAsListsOptionsNameIt() {
        val view =
            dev.npn.core.app.SavedView(
                id = "v",
                name = "Bills",
                filter =
                    dev.npn.core.app
                        .LibraryFilter(tagsAll = listOf("invoice"), reviewed = false)
                        .withFieldBounds("docDate", from = "2026-01-01"),
                sort =
                    dev.npn.core.app
                        .LibrarySort(dev.npn.core.app.SortField.Created, ascending = true),
            )
        val json = view.toJson()
        assertEquals("created", json.sort)
        assertTrue(json.ascending)
        assertEquals(listOf("invoice"), json.filter.tag)
        assertEquals(false, json.filter.reviewed)
        assertEquals(mapOf("docDate" to "2026-01-01"), json.filter.from)
        assertEquals(emptyMap(), json.filter.to)
        assertEquals(
            "field:amount",
            dev.npn.core.app.SortField
                .Field("amount")
                .listName(),
        )
    }

    /**
     * A command prints through `emit` (its text and its JSON) and nothing else, so `--json` can never
     * get a stray line of text, and every line of text goes through the one escape of control
     * characters. Only `Command.kt` reaches the streams.
     */
    @Test
    fun commandsPrintOnlyThroughTheirOutput() {
        val sources = File("src/main/kotlin/dev/npn/cli")
        for (name in listOf("ReadCommands.kt", "WriteCommands.kt", "Documents.kt", "LocalCommands.kt", "Skill.kt")) {
            val text = File(sources, name).readText()
            for (stream in listOf("io.out", "io.err", "System.out", "System.err")) {
                assertFalse(stream in text, "$name writes to $stream: print through emit (Command.kt)")
            }
        }
    }

    @Test
    fun terminalSafeShowsEveryControlCharacterButANewlineAndATab() {
        assertEquals("plain\ttext\nline", terminalSafe("plain\ttext\nline"))
        assertEquals(
            "a\\x1b[31mb\nc\\x07\\x0d\\x7f\\x85\\x00",
            terminalSafe("a\u001b[31mb\r\nc\u0007\r\u007f\u0085\u0000"),
        )
    }

    @Test
    fun aCountOfOneIsSingular() {
        assertEquals("1 document", documents(1))
        assertEquals("0 documents", documents(0))
        assertEquals("3 documents", documents(3))
    }

    @Test
    fun withJsonStdoutHoldsJsonAndStderrNothingButAnError() =
        runBlocking {
            CliRig().use { rig ->
                rig.twoDocuments()
                val cut = rig.run("list", "--ids", "--json", "--limit", "1")
                assertEquals(1, cut.json(DocumentsJson.serializer()).documents.size, cut.toString())
                assertEquals("", cut.err, cut.toString())
                val skill = rig.run("skill", "--json")
                assertEquals(0, skill.code, skill.toString())
                val text =
                    NpnJson.Lenient
                        .parseToJsonElement(skill.out)
                        .jsonObject["skill"]
                        ?.jsonPrimitive
                        ?.content
                assertTrue(text.orEmpty().startsWith("---\nname: no-papers-needed"), skill.toString())
            }
        }

    @Test
    fun documentTextReachesTheTerminalWithItsControlCharactersShown() =
        runBlocking {
            CliRig().use { rig ->
                val (bill, _) = rig.twoDocuments()
                val title = "Bill\u001b[2J\u001b]0;owned\u0007 March\rX"
                assertEquals(0, rig.run("set", "title=$title", bill).code)

                fun Ran.isClean() = out.none { it.isISOControl() && it != '\n' && it != '\t' }
                for (argv in listOf(listOf("list"), listOf("show", bill), listOf("trash", bill, "--dry-run"))) {
                    val ran = rig.run(*argv.toTypedArray())
                    assertEquals(0, ran.code, "$argv\n$ran")
                    assertTrue(ran.isClean(), "$argv\n$ran")
                    assertTrue("Bill\\x1b[2J\\x1b]0;owned\\x07 March\\x0dX" in ran.out, "$argv\n$ran")
                }
                // JSON carries the title as it is: a script gets what the library holds.
                assertEquals(title, rig.listed().getValue(bill).title)

                val text =
                    rig.runWrapped("text", bill, reads = { real ->
                        object : LibraryReads by real {
                            override suspend fun text(docId: String) = "page\u001b[31m one\r\nnext\tcolumn"
                        }
                    })
                assertEquals(0, text.code, text.toString())
                assertEquals("page\\x1b[31m one\nnext\tcolumn\n", text.out)
            }
        }

    @Test
    fun anErrorMessageReachesTheTerminalWithItsControlCharactersShown() {
        val err = ByteArrayOutputStream()
        val io =
            CliIo(
                PrintStream(ByteArrayOutputStream()),
                PrintStream(err, true, Charsets.UTF_8),
                ByteArray(0).inputStream(),
                Path.of("/"),
            )
        // A saved view's name, as "No saved view" quotes it, from a library another device wrote.
        CliHost.fail(io, json = false, Exit.USAGE, "No saved view \"\u001b]0;owned\u0007\".")
        assertEquals("No saved view \"\\x1b]0;owned\\x07\".\n", err.toString(Charsets.UTF_8))
    }
}
