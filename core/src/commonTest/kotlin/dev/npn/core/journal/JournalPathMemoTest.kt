package dev.npn.core.journal

import io.kotest.matchers.shouldBe
import kotlin.test.Test

class JournalPathMemoTest {
    private val hash = "ab" + "0".repeat(62)
    private val paths =
        listOf(
            JournalPaths.objectPath(hash),
            JournalPaths.objectPath(hash, snapshot = true),
            ".npn/journal/objects-v3-ab/$hash.jsonl",
            ".npn/journal/objects-v2-ab",
            ".npn/journal/objects-v2-ab/.$hash.dev1.n1.part",
            ".npn/journal/objects-v2-ab/~syncthing~$hash.jsonl.tmp",
            ".npn/journal/objects-v2-ab/notes.txt",
            ".npn/journal/objects-v2-ab/x\\$hash.jsonl",
            ".npn/journal/dev1/0001.jsonl",
        )

    @Test
    fun answersAsJournalPathsDoesForEveryKindOfPath() {
        val memo = JournalPathMemo()

        val first = memo.forListing(paths)
        val again = memo.forListing(paths)

        for (path in paths) {
            val expected = JournalPathInfo(JournalPaths.objectStoreVersion(path), JournalPaths.classify(path))
            first.getValue(path) shouldBe expected
            again.getValue(path) shouldBe expected
        }
    }

    @Test
    fun keepsOnlyTheLatestListingsPaths() {
        val memo = JournalPathMemo()
        val staging = ".npn/journal/objects-v2-ab/.$hash.dev1.n1.part"

        memo.forListing(paths)
        val later = memo.forListing(listOf(JournalPaths.objectPath(hash)))

        later.keys shouldBe setOf(JournalPaths.objectPath(hash))
        // A path the latest listing dropped is worked out anew if it comes back, to the same answer.
        memo.forListing(listOf(staging)).getValue(staging) shouldBe JournalPathInfo.of(staging)
    }
}
