package dev.npn.cli

import dev.npn.core.app.DocListItem
import dev.npn.core.app.LibraryFilter
import dev.npn.core.app.LibrarySort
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

/**
 * The documents [refs] name, in their order: each a full id or a prefix of at least eight hex digits
 * that one document alone starts with, in the trash, missing its file or neither. `-` reads further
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
    // Every id the library knows, read once and only for a prefix: a full id is looked up alone.
    var known: List<String>? = null
    return all
        .distinct()
        .map { ref ->
            val id =
                if (ref.length == FULL_ID && hex.matches(ref)) {
                    ref
                } else {
                    val ids =
                        known
                            ?: (
                                documents(LibraryFilter(), LibrarySort()).map { it.doc.docId } +
                                    trashed().map { it.doc.docId } +
                                    missingIds()
                            ).distinct().also { known = it }
                    byPrefix(ref, ids)
                }
            document(id) ?: throw CliFailure(Exit.NO_DOCUMENT, "No document has the id $id.")
        }
}

private fun byPrefix(
    ref: String,
    ids: List<String>,
): String {
    if (ref.length < MIN_PREFIX || !hex.matches(ref)) {
        throw CliFailure(
            Exit.NO_DOCUMENT,
            "\"$ref\" is not a document id: give the id, or at least its first $MIN_PREFIX hex digits.",
        )
    }
    val matches = ids.filter { it.startsWith(ref) }
    return matches.singleOrNull()
        ?: throw CliFailure(
            Exit.NO_DOCUMENT,
            if (matches.isEmpty()) {
                "No document's id starts with $ref."
            } else {
                "${matches.size} documents' ids start with $ref; give more digits."
            },
        )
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
