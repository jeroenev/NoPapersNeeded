@file:OptIn(ExperimentalKotest::class) // checkAll's PropTestConfig overload.

package dev.npn.core.index

import dev.npn.core.journal.EventHistoryGen
import dev.npn.core.journal.FoldedState
import dev.npn.core.journal.JournalOp
import dev.npn.core.journal.propTest
import io.kotest.assertions.withClue
import io.kotest.common.ExperimentalKotest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test

/**
 * A fold of a few events projects every document they change, as a full fold would: a relink that
 * arrives in any order names each document that now resolves elsewhere, or that now shows another
 * document's metadata, those on a loop it closes or opens included.
 */
class FoldScopeRelinkTest {
    @Test
    fun aRelinksScopeNamesEveryDocumentItChanges() =
        propTest {
            checkAll(PropTestConfig(iterations = 200), Arb.long()) { seed ->
                val relinks =
                    EventHistoryGen(seed, deviceCount = 3, eventCount = 150)
                        .generate()
                        .filter { it.op is JournalOp.Relink }
                        .shuffled(Random(seed))
                val docs = relinks.flatMapTo(HashSet()) { listOf(it.doc!!, (it.op as JournalOp.Relink).newDoc) }
                val state = FoldedState()

                fun shown() = docs.associateWith { state.resolveDocId(it) to state.predecessorsOf(it) }
                for (event in relinks) {
                    val before = shown()
                    state.apply(event)
                    val after = shown()
                    val scope = FoldScope.Events.of(state, listOf(event), emptySet()).docs
                    withClue("seed $seed, $event") {
                        docs.filter { before[it] != after[it] && it !in scope }.shouldBeEmpty()
                    }
                }
            }
        }
}
