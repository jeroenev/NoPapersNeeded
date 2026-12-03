package dev.npn.cli

import dev.npn.core.app.DocListItem
import dev.npn.core.fs.NpnPaths
import dev.npn.core.model.FieldDef
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.FieldParse
import dev.npn.core.model.FieldValues

// How a command's arguments name documents and field values, shared by the read and write commands.

/** The shortest prefix accepted for a document id. */
private const val MIN_PREFIX = 8

/** The argument that stands for "the document ids on stdin, one per line". */
internal const val STDIN = "-"

private val hex = Regex("^[0-9a-f]+$")

/** How many of the documents a prefix matches an ambiguous prefix's message names. */
private const val NAMED = 5

/** A reference that names no one document: [ref] as given, and why, as a result's detail says it. */
internal class Unresolved(
    val ref: String,
    /** Why, in a few words for a result's detail ("no document has this id"). */
    val why: String,
    /** Why, as a sentence for stderr. */
    val sentence: String,
) : Lookup {
    fun result() = ResultJson(ref, ResultJson.FAILED, why)
}

/** What the references of a command over several documents name: the documents, and the ones that name none. */
internal class Resolution(
    /** The documents named, in their order and each once, however many ways it was named. */
    val documents: List<DocListItem>,
    /** The references that name no document, or several; each is a failed item of the command. */
    val unresolved: List<Unresolved>,
) {
    fun unresolvedResults(): List<ResultJson> = unresolved.map { it.result() }
}

/**
 * The documents [refs] name, for a command over several: each a full id or a prefix of at least eight
 * hex digits that one document alone starts with, in the trash, missing its file or neither. A
 * document deleted for good is no document. `-` reads further references from stdin, one per line.
 * A reference that is no id at all is a mistake in the command line: [Exit.USAGE], before anything
 * is looked up. One that names no document, or several, is set apart in [Resolution.unresolved], so
 * the command goes on with the rest; when none names a document, it fails with [Exit.NO_DOCUMENT].
 */
internal suspend fun LibraryReads.resolveEach(
    refs: List<String>,
    io: CliIo,
): Resolution {
    val all = refs(refs, io)
    // Whole ids of live documents, the usual case (`list --ids | tag add x -`), are read in one pass;
    // the rest one by one, as the index finds each.
    val live =
        liveDocuments(all.filter { it.length == NpnPaths.SHA256_HEX_LENGTH }).associateBy { it.doc.docId }
    val found = all.map { ref -> live[ref]?.let(::Found) ?: lookUp(ref) }
    val documents = found.filterIsInstance<Found>().map { it.item }.distinctBy { it.doc.docId }
    val unresolved = found.filterIsInstance<Unresolved>()
    if (documents.isEmpty()) throw CliFailure(Exit.NO_DOCUMENT, unresolved.joinToString(" ") { it.sentence })
    return Resolution(documents, unresolved)
}

/**
 * The one document [refs] name, for a command that takes one: as [resolveEach] finds it, but a
 * reference that names none, or several, fails with [Exit.NO_DOCUMENT], and more than one document
 * (`-` reading several from stdin) is a usage error that [several] words.
 */
internal suspend fun LibraryReads.resolveSingle(
    refs: List<String>,
    io: CliIo,
    several: String,
): DocListItem {
    val found = resolveEach(refs, io)
    found.unresolved.firstOrNull()?.let { throw CliFailure(Exit.NO_DOCUMENT, it.sentence) }
    return found.documents.singleOrNull() ?: throw CliFailure(Exit.USAGE, several)
}

/** [refs] with `-` read from stdin, trimmed, in lower case and each once; each checked to be an id at all. */
private fun refs(
    refs: List<String>,
    io: CliIo,
): List<String> {
    val piped by lazy { io.stdin.bufferedReader().readLines() }
    val all =
        refs
            .flatMap { ref -> if (ref == STDIN) piped else listOf(ref) }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
    if (all.isEmpty()) throw CliFailure(Exit.USAGE, "No document given.")
    all.firstOrNull { it.length !in MIN_PREFIX..NpnPaths.SHA256_HEX_LENGTH || !hex.matches(it) }?.let { ref ->
        throw CliFailure(
            Exit.USAGE,
            "\"$ref\" is not a document id: give the id, or at least its first $MIN_PREFIX hex digits.",
        )
    }
    return all
}

/** What one reference names: a document ([Found]), or none ([Unresolved]). */
internal sealed interface Lookup

private class Found(
    val item: DocListItem,
) : Lookup

/** The document [ref] names: a full id and a prefix are looked up alike, by the index, never by listing it. */
private suspend fun LibraryReads.lookUp(ref: String): Lookup {
    // One more than it names says whether there are more.
    val ids = docIdsWithPrefix(ref, NAMED + 1)
    val item = ids.singleOrNull()?.let { id -> document(id)?.takeUnless { it.doc.deleted } }
    return item?.let { Found(it) } ?: unresolved(ref, ids)
}

/** Why [ref] names no one document: [ids], the ones it starts, are none or several (or the one is gone). */
private fun unresolved(
    ref: String,
    ids: List<String>,
): Unresolved =
    when {
        // One id that is no document now (deleted for good), or a whole id no document has.
        ids.size == 1 || (ids.isEmpty() && ref.length == NpnPaths.SHA256_HEX_LENGTH) -> {
            Unresolved(ref, "no document has this id", "No document has the id ${ids.singleOrNull() ?: ref}.")
        }

        ids.isEmpty() -> {
            Unresolved(ref, "no document's id starts with this", "No document's id starts with $ref.")
        }

        else -> {
            val more = if (ids.size > NAMED) ", ..." else ""
            val listed = ids.take(NAMED).joinToString(", ") + more
            Unresolved(
                ref,
                "several documents' ids start with this: $listed; give more digits",
                "Several documents' ids start with $ref: $listed. Give more digits.",
            )
        }
    }

/** `key=value` as a pair, null when [text] is none; the value may be empty and may itself contain `=`. */
internal fun assignment(text: String): Pair<String, String>? {
    val at = text.indexOf('=')
    return if (at <= 0) null else text.substring(0, at).trim() to text.substring(at + 1)
}

/**
 * [assignments] as field writes: each key as the registry spells it, each value in the canonical
 * form of the field's type, null for an empty value (which clears the field). A key the library does
 * not define is refused, so a typo never makes a new field; a value that does not fit the field's
 * type is refused before anything is written. A key given twice was refused as the command line was
 * parsed ([assignments], [repeatedKey]).
 */
internal fun fieldEdits(
    assignments: List<Pair<String, String>>,
    defs: List<FieldDef>,
): Map<String, String?> =
    assignments.associate { (key, raw) ->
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
private fun tagSpelling(
    typed: String,
    names: List<String>,
): String = names.firstOrNull { it == typed } ?: names.firstOrNull { it.equals(typed, ignoreCase = true) } ?: typed

/**
 * The library's tags, to spell each tag a command is given as the library does ([tagSpelling]): the
 * one way a command reads or writes by a tag, so `list --not-tag Invoice` leaves out the documents
 * tagged `invoice`, which `tag add` and `tag remove` would take `Invoice` to name too.
 */
internal class TagNames(
    private val names: List<String>,
) {
    fun spell(typed: String): String = tagSpelling(typed, names)

    fun spell(typed: List<String>): List<String> = typed.map { spell(it) }.distinct()
}

internal suspend fun LibraryReads.tagNames(): TagNames = TagNames(tags().map { it.name })
