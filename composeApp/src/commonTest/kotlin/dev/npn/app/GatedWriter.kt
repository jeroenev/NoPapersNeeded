package dev.npn.app

import dev.npn.core.app.MetadataWriter
import dev.npn.core.testing.FakeMetadataWriter
import kotlinx.coroutines.CompletableDeferred

/** A writer whose field edits wait for [finish] once they have [started], then land in [fake]. */
internal class GatedWriter(
    val fake: FakeMetadataWriter = FakeMetadataWriter(),
) : MetadataWriter by fake {
    val started = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()

    override suspend fun applyEdits(
        docIds: List<String>,
        addTags: List<String>,
        fields: Map<String, String?>,
        fillOnly: Boolean,
    ) {
        started.complete(Unit)
        finish.await()
        fake.applyEdits(docIds, addTags, fields, fillOnly)
    }
}
