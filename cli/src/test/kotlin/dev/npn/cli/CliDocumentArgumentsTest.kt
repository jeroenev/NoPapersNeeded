package dev.npn.cli

import dev.npn.core.app.DocListItem
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How commands find the documents they are given: ids, prefixes, stdin, and ids that name none. */
class CliDocumentArgumentsTest {
    /**
     * `show` of [prefix], where the index answers [ids]: at most as many as it is asked for, as the
     * real query does.
     */
    private suspend fun CliRig.showMatching(
        prefix: String,
        ids: List<String>,
    ): Ran =
        runWrapped("show", prefix, reads = { real ->
            object : LibraryReads by real {
                override suspend fun docIdsWithPrefix(
                    prefix: String,
                    limit: Int,
                ) = ids.take(limit)
            }
        })

    @Test
    fun aDocumentIsNamedByAPrefixOfEightOrMoreDigits() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            // Too short to be an id at all: the command line is wrong, as for any other argument.
            rig.run("show", bill.take(4)).exits(Exit.USAGE)
            rig.run("show", "00000000").exits(Exit.NO_DOCUMENT)
            rig.run("show", bill.take(8)).exits()
            val viaStdin = rig.run("path", "-", stdin = "$bill\n".toByteArray()).exits()
            assertTrue(viaStdin.out.trim().endsWith(".pdf"), viaStdin.out)
        }

    @Test
    fun aDocumentWhoseFileIsGoneIsFoundByAPrefixToo() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val path = rig.run("path", bill).out.trim()
            Files.delete(Path.of(path))
            rig.run("rescan").exits()

            val shown = rig.run("show", bill.take(8), "--json").json(ShowJson.serializer())
            assertEquals(bill, shown.document.id)
            assertTrue(shown.document.missing)
        }

    @Test
    fun aDeletedDocumentIsNoDocument() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val deleted = { real: LibraryReads ->
                object : LibraryReads by real {
                    override suspend fun document(docId: String) =
                        real.document(docId)?.let { it.copy(doc = it.doc.copy(deleted = true)) }

                    // A document deleted for good is not live either.
                    override suspend fun liveDocuments(docIds: List<String>) = emptyList<DocListItem>()
                }
            }
            rig.runWrapped("show", bill, reads = deleted).exits(Exit.NO_DOCUMENT)
            rig.runWrapped("show", bill.take(8), reads = deleted).exits(Exit.NO_DOCUMENT)
        }

    @Test
    fun aPrefixSeveralDocumentsStartWithNamesThemAll() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            // Two real ids that share eight digits are not to be had: the index is asked, and answers both.
            val ran = rig.showMatching(bill.take(8), listOf(bill, letter)).exits(Exit.NO_DOCUMENT)
            assertTrue(bill in ran.err && letter in ran.err, ran.toString())
        }

    @Test
    fun anAmbiguousPrefixNamesFiveIdsAndSaysWhenThereAreMore() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val prefix = bill.take(8)

            fun ids(count: Int) = (1..count).map { prefix + it.toString().padStart(56, '0') }

            val five = rig.showMatching(prefix, ids(5)).exits(Exit.NO_DOCUMENT)
            assertTrue(ids(5).all { it in five.err }, five.toString())
            assertFalse("..." in five.err, five.toString())
            val seven = rig.showMatching(prefix, ids(7)).exits(Exit.NO_DOCUMENT)
            assertTrue(ids(5).all { it in seven.err }, seven.toString())
            assertFalse(ids(7)[5] in seven.err, seven.toString())
            assertTrue(", ..." in seven.err, seven.toString())
        }

    @Test
    fun aCommandThatTakesOneDocumentRefusesSeveralOnStdin() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val before = rig.libraryState()
            val two = "$bill\n$letter\n".toByteArray()
            for (argv in listOf(
                listOf("show", "-"),
                listOf("text", "-"),
                listOf("rename", "-", "new"),
                listOf("move", "-", "Elsewhere"),
            )) {
                val ran = rig.run(*argv.toTypedArray(), stdin = two).exits(Exit.USAGE, argv)
                assertTrue("${argv.first()} takes one document" in ran.err, "$argv\n$ran")
            }
            // The same document twice is one document.
            val once = rig.run("show", "-", "--json", stdin = "$bill\n${bill.take(8)}\n".toByteArray())
            assertEquals(bill, once.json(ShowJson.serializer()).document.id)
            assertEquals(before, rig.libraryState())
        }

    @Test
    fun anUnknownIdAmongSeveralIsAFailedItemAndTheRestAreDone() =
        rigTest { rig ->
            val (bill, letter) = rig.twoDocuments()
            val gone = "0".repeat(64)
            val tagged = rig.run("tag", "add", "todo", bill, "00000000", letter, gone, "--json")
            val results = tagged.results(Exit.PARTIAL).results
            assertEquals(
                listOf(
                    bill to ResultJson.DONE,
                    letter to ResultJson.DONE,
                    "00000000" to ResultJson.FAILED,
                    gone to ResultJson.FAILED,
                ),
                results.map { it.item to it.outcome },
            )
            assertEquals(listOf(null, null), results.filter { it.failed }.map { it.id })
            assertEquals(
                listOf("no document's id starts with this", "no document has this id"),
                results.filter { it.failed }.map { it.detail },
            )
            assertEquals(listOf("invoice", "todo"), rig.listed().getValue(bill).tags)

            // Only unknown ids: no document, as for one.
            rig.run("tag", "add", "todo", "00000000", gone, "--json").error(Exit.NO_DOCUMENT)

            // Something that is no id at all is a mistake in the command line: nothing is done.
            val before = rig.libraryState()
            rig.run("tag", "add", "other", bill, "not-an-id").exits(Exit.USAGE)
            assertEquals(before, rig.libraryState())

            // A dry run says the same, and the bulk count is of the documents found.
            val dry = rig.run("trash", bill, gone, "--dry-run", "--json").results(Exit.PARTIAL)
            assertEquals(listOf(ResultJson.WOULD, ResultJson.FAILED), dry.results.map { it.outcome })
        }

    @Test
    fun theReadsOfSeveralDocumentsGoOnPastAnUnknownId() =
        rigTest { rig ->
            val (bill, _) = rig.twoDocuments()
            val path = rig.run("path", bill, "00000000", "--json").exits(Exit.PARTIAL)
            val paths = path.parsed(PathsJson.serializer()).paths
            assertEquals(listOf(bill, "00000000"), paths.map { it.id })
            assertEquals(listOf(null, "no document's id starts with this"), paths.map { it.reason })

            val out = Files.createDirectories(rig.dir.resolve("out"))
            val exported = rig.run("export", bill, "00000000", "--dir", out.toString(), "--json").results(Exit.PARTIAL)
            assertEquals(listOf(ResultJson.DONE, ResultJson.FAILED), exported.results.map { it.outcome })
            assertEquals(1, Files.list(out).use { it.count() })
            // One document to one file: an unknown id is no document.
            rig.run("export", "00000000", "-o", "-").exits(Exit.NO_DOCUMENT)
        }
}
