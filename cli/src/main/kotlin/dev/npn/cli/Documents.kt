package dev.npn.cli

import dev.npn.core.app.DocListItem
import dev.npn.core.model.FieldDef
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.FieldParse
import dev.npn.core.model.FieldValues

// How a command's arguments name documents and field values, shared by the read and write commands.

/** A full document id: the SHA-256 of its bytes, in hex. */
private const val FULL_ID = 64

/** The shortest prefix accepted for a document id. */
private const val MIN_PREFIX = 8

/** The argument that stands for "the document ids on stdin, one per line". */
internal const val STDIN = "-"

private val hex = Regex("^[0-9a-f]+$")

/** How many of the documents a prefix matches an ambiguous prefix's message names. */
private const val NAMED = 5

/**
 * The documents [refs] name, in their order and each once, however many ways it was named: each a
 * full id or a prefix of at least eight hex digits that one document alone starts with, in the
 * trash, missing its file or neither. A document deleted for good is no document. `-` reads further
 * references from stdin, one per line. Fails with [Exit.NO_DOCUMENT] on the first that names none or
 * several.
 */
internal suspend fun LibraryReads.resolve(
    refs: List<String>,
    io: CliIo,
): List<DocListItem> {
    val piped by lazy { io.stdin.bufferedReader().readLines() }
    val all =
        refs
            .flatMap { ref -> if (ref == STDIN) piped else listOf(ref) }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
    if (all.isEmpty()) throw CliFailure(Exit.USAGE, "No document given.")
    return all
        .distinct()
        .map { resolveOne(it) }
        .distinctBy { it.doc.docId }
}

/** The document [ref] names: a full id and a prefix are looked up alike, by the index, never by listing it. */
private suspend fun LibraryReads.resolveOne(ref: String): DocListItem {
    val ids = if (ref.length in MIN_PREFIX..FULL_ID && hex.matches(ref)) docIdsWithPrefix(ref, NAMED) else null
    val id = ids?.singleOrNull() ?: throw CliFailure(Exit.NO_DOCUMENT, unresolved(ref, ids))
    return document(id)?.takeUnless { it.doc.deleted }
        ?: throw CliFailure(Exit.NO_DOCUMENT, "No document has the id $id.")
}

/** Why [ref] names no one document: it is no id, or [ids] (the ones it starts) are none or several. */
private fun unresolved(
    ref: String,
    ids: List<String>?,
): String =
    when {
        ids == null -> {
            "\"$ref\" is not a document id: give the id, or at least its first $MIN_PREFIX hex digits."
        }

        ids.isEmpty() && ref.length == FULL_ID -> {
            "No document has the id $ref."
        }

        ids.isEmpty() -> {
            "No document's id starts with $ref."
        }

        else -> {
            val more = if (ids.size == NAMED) ", ..." else ""
            "Several documents' ids start with $ref: ${ids.joinToString(", ")}$more. Give more digits."
        }
    }

/** `key=value` as a pair; the value may be empty and may itself contain `=`. */
internal fun assignment(text: String): Pair<String, String> {
    val at = text.indexOf('=')
    if (at <= 0) throw CliFailure(Exit.USAGE, "\"$text\" is not key=value.")
    return text.substring(0, at).trim() to text.substring(at + 1)
}

/**
 * [assignments] as field writes: each key as the registry spells it, each value in the canonical
 * form of the field's type, null for an empty value (which clears the field). A key the library does
 * not define is refused, so a typo never makes a new field; a value that does not fit the field's
 * type is refused before anything is written.
 */
internal fun fieldEdits(
    assignments: List<String>,
    defs: List<FieldDef>,
): Map<String, String?> =
    assignments.associate { text ->
        val (key, raw) = assignment(text)
        val def = fieldNamed(key, defs)
        when (val parsed = FieldValues.canonicalize(def.type, raw)) {
            is FieldParse.Ok -> def.key to parsed.canonical

            is FieldParse.Invalid -> throw CliFailure(
                Exit.USAGE,
                "\"${parsed.raw}\" is not a value for ${def.key} (${def.type.wire}). " +
                    "Dates are yyyy-MM-dd, numbers plain digits with \".\" for decimals.",
            )
        }
    }

/** The definition of the field [key] names, compared as the registry compares keys. */
internal fun fieldNamed(
    key: String,
    defs: List<FieldDef>,
): FieldDef =
    defs.firstOrNull { FieldKeys.sameKey(it.key, key) }
        ?: throw CliFailure(
            Exit.USAGE,
            "This library has no field \"$key\". Its fields: ${defs.joinToString(", ") { it.key }}.",
        )

/**
 * [typed] as the library spells the tag among [names]: the very spelling if it has it, else the one
 * it has in another case, so a command never makes a case variant of a tag (`Invoice` beside
 * `invoice`); [typed] itself for a new tag.
 */
internal fun tagSpelling(
    typed: String,
    names: List<String>,
): String = names.firstOrNull { it == typed } ?: names.firstOrNull { it.equals(typed, ignoreCase = true) } ?: typed
