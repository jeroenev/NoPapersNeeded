package dev.npn.cli

import dev.npn.core.settings.CliAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What `--json` prints for the library's own types: its wire format, which core's types do not decide. */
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

    @Test
    fun aCountOfOneIsSingular() {
        assertEquals("1 document", documents(1))
        assertEquals("0 documents", documents(0))
        assertEquals("3 documents", documents(3))
    }
}
