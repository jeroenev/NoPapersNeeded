package dev.npn.core.sync

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import kotlin.test.Test

/** The remote's copy of a document a relink superseded goes only for its successor's verified bytes. */
internal class SyncEngineSupersededTest : SyncEngineTestBase() {
    @Test
    fun itStaysWhenTheSuccessorsFileWasReplacedSinceTheLastRescan() =
        withPair { pair ->
            val old = pair.importOnA("old.pdf", "linked away")
            pair.a.session.syncCompleted()
            val new = pair.importOnA("new.pdf", "took its place")
            pair.a.session.maintenance
                .applyRelink(old, new)
            val replaced = pair.a.libRoot.resolve("inbox/new.pdf")
            Files.write(replaced, pdf("something else"))

            val report = pair.a.session.syncCompleted()
            report.deletedRemote shouldBe 0
            report.conflicts.map { it.kind } shouldContain ConflictKind.LOCAL_CHANGED
            pair.remote.exists("inbox/old.pdf").shouldBeTrue()

            Files.write(replaced, pdf("took its place"))
            pair.a.session.syncCompleted()
            pair.remote.exists("inbox/old.pdf").shouldBeFalse()
            pair.remote.fileBytesEqual("inbox/new.pdf", pdf("took its place")).shouldBeTrue()
        }

    /** The successor's only copy, in the cloud, goes between the listing and the delete. */
    @Test
    fun itStaysWhenTheSuccessorsCopyLeftTheRemoteSinceTheListing() =
        withPair { pair ->
            val old = pair.importOnA("old.pdf", "linked away")
            val new = pair.importOnA("new.pdf", "took its place")
            pair.a.session.syncCompleted()
            pair.a.session.maintenance
                .applyRelink(old, new)
            Files.delete(pair.a.libRoot.resolve("inbox/new.pdf"))
            pair.a.session.ingest
                .rescan()
            pair.remote.failDownloads += "inbox/new.pdf"

            pair.remote.onceBeforeStat("inbox/old.pdf") { Files.delete(pair.remote.root.resolve("inbox/new.pdf")) }
            val report = pair.a.session.syncCompleted()
            report.deletedRemote shouldBe 0
            report.conflicts.map { it.kind } shouldContain ConflictKind.REMOTE_CHANGED
            pair.remote.exists("inbox/old.pdf").shouldBeTrue()
        }
}
