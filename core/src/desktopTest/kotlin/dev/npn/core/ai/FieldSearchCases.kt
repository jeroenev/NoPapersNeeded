package dev.npn.core.ai

import io.kotest.assertions.withClue
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

internal typealias SearchArgs = LibraryAiTools.SearchFieldsTool.Args

/** One `search_fields` call by [args]: its answer holds every one of [finds] and not [lacks]. */
internal data class FieldSearch(
    val args: SearchArgs,
    val finds: List<String>,
    val lacks: String? = null,
)

/** Runs each named [FieldSearch] against this tool, naming the case that fails. */
internal suspend fun LibraryAiTools.SearchFieldsTool.answers(cases: List<Pair<String, FieldSearch>>) {
    for ((name, search) in cases) {
        withClue(name) {
            val out = execute(search.args)
            search.finds.forEach { out shouldContain it }
            search.lacks?.let { out shouldNotContain it }
        }
    }
}
