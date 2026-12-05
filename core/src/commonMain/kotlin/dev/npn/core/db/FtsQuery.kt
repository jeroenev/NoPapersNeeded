package dev.npn.core.db

/** Shared helpers for building safe FTS5 MATCH expressions. */
object FtsQuery {
    /**
     * Sanitize a user query into a safe MATCH expression. FTS5 treats bareword tokens as an
     * implicit AND; wrapping each token in double quotes avoids syntax errors from stray
     * operator characters while still matching every term. A trailing `*` is added for prefix
     * matching on the last token to make search feel incremental.
     */
    fun sanitize(query: String): String {
        val tokens = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return "\"\""
        return tokens
            .mapIndexed { i, t ->
                val cleaned = t.replace("\"", "").replace("\u0000", "")
                if (cleaned.isEmpty()) {
                    ""
                } else if (i == tokens.lastIndex) {
                    "\"$cleaned\"*"
                } else {
                    "\"$cleaned\""
                }
            }.filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { "\"\"" }
    }

    /**
     * A MATCH expression for terms starting with [term], taken whole: one quoted string (its quotes
     * doubled, as FTS5 escapes them) with a trailing `*`.
     */
    fun prefix(term: String): String = "\"${term.replace("\"", "\"\"")}\"*"

    /** What a snippet ([FtsDao.snippetsChunk]) marks the start of each hit with: `char(1)`. */
    const val SNIPPET_START = "\u0001"

    /** What a snippet marks the end of each hit with: `char(2)`. */
    const val SNIPPET_END = "\u0002"

    /** [snippet] as plain text, without its hit marks. */
    fun plainSnippet(snippet: String): String = snippet.replace(SNIPPET_START, "").replace(SNIPPET_END, "")
}
