package dev.npn.core.ai

import dev.npn.core.model.FieldDef
import dev.npn.core.model.FieldKeys
import dev.npn.core.model.FieldType
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlin.test.Test

private val seeds = FieldKeys.seedDefinitions().associateBy { it.key }

/** The seeded field [key] as the model is asked to fill it. */
private fun spec(
    key: String,
    mode: AiFieldMode = AiFieldMode.ALL,
    vocabulary: List<String> = emptyList(),
) = AiFieldSpec(seeds.getValue(key), mode, vocabulary)

class AiTextTest {
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    @Test
    fun extractDocRefsReadsEachValidRefOnce() {
        val cases =
            listOf(
                "finds a valid hex ref" to ("see [doc:$hashA] here" to listOf(hashA)),
                "lowercases the hash" to ("[doc:${"A".repeat(64)}]" to listOf(hashA)),
                "dedupes, keeping first-occurrence order" to
                    ("[doc:$hashB] then [doc:$hashA] and again [doc:$hashB]" to listOf(hashB, hashA)),
                "ignores short or invalid hashes and plain brackets" to
                    ("[doc:abc] [see above] plain [brackets]" to emptyList()),
            )
        for ((name, case) in cases) withClue(name) { extractDocRefs(case.first) shouldContainExactly case.second }
    }

    /** A transcription reply read as the page's text, "" for a page reported blank, or null for no answer. */
    @Test
    fun parseTranscriptionReadsThePageText() {
        val cases =
            listOf(
                "returns the page text" to ("Invoice 42\nAcme Corporation" to "Invoice 42\nAcme Corporation"),
                // The text goes verbatim into a write-once sidecar and the search index, so the page's own
                // layout must survive; only the reply's outer whitespace is dropped.
                "keeps internal line breaks and blank lines" to
                    ("\n  line one\n\nline two  \n" to "line one\n\nline two"),
                "unwraps a code fence the model added" to ("```\nInvoice 42\nAcme\n```" to "Invoice 42\nAcme"),
                "unwraps a code fence with a language" to ("```text\nInvoice 42\n```" to "Invoice 42"),
                // "" is a definitive answer, not a failure: retrying would only buy the same one again.
                "reports an explicitly blank page as empty text" to (AiText.BLANK_PAGE_MARKER to ""),
                "reports a padded blank-page marker as empty text" to ("  [[blank]]  " to ""),
                // null, not "": the page's text is still unknown, so the caller may retry.
                "reports an empty reply as no answer" to ("" to null),
                "reports a whitespace reply as no answer" to ("   \n  " to null),
                // Only a reply that is nothing but the marker means "blank"; a page quoting it is content.
                "keeps a page whose text merely mentions the marker" to
                    (
                        "The form says ${AiText.BLANK_PAGE_MARKER} here" to
                            "The form says ${AiText.BLANK_PAGE_MARKER} here"
                    ),
            )
        for ((name, case) in cases) withClue(name) { AiText.parseTranscription(case.first) shouldBe case.second }
    }
}

/**
 * Parsing/validation behavior for [AiText.parseFieldSuggestion]: the field half of a reply, judged
 * per requested [AiFieldSpec]. Each case asks for exactly the fields it asserts on, since a run only
 * ever accepts what it asked for. Values now key on the registry key (`docDate`, not `date`).
 */
class ParseFieldSuggestionTest {
    private fun numberField(key: String) =
        AiFieldSpec(
            FieldDef(key, key, FieldType.NUMBER, showByDefault = false, aiEnabled = false, position = 9),
            AiFieldMode.ALL,
        )

    /** Parse [body] as a JSON object and run [AiText.parseFieldSuggestion] over it. */
    private fun parse(
        body: String,
        fields: List<AiFieldSpec>,
        currentFields: Map<String, String> = emptyMap(),
    ): FieldSuggestion = AiText.parseFieldSuggestion(Json.decodeFromString(body), currentFields, fields)

    private val allThree =
        listOf(spec(FieldKeys.TITLE), spec(FieldKeys.CORRESPONDENT), spec(FieldKeys.DOC_DATE))

    @Test
    fun readsEveryRequestedField() {
        val result =
            parse(
                """{"title": "Invoice Jan", "correspondent": "Acme", "docDate": "2024-01-15"}""",
                fields = allThree,
            )
        result shouldBe
            FieldSuggestion(
                mapOf(
                    FieldKeys.TITLE to "Invoice Jan",
                    FieldKeys.CORRESPONDENT to "Acme",
                    FieldKeys.DOC_DATE to "2024-01-15",
                ),
            )
    }

    @Test
    fun nullAndMissingFieldsStayEmpty() {
        parse("""{"title": null}""", fields = listOf(spec(FieldKeys.TITLE))) shouldBe FieldSuggestion.EMPTY
    }

    @Test
    fun blankValuesAreDropped() {
        parse(
            """{"title": "  ", "correspondent": "", "docDate": " "}""",
            fields = allThree,
        ) shouldBe FieldSuggestion.EMPTY
    }

    @Test
    fun valuesEqualToCurrentAreDropped() {
        val result =
            parse(
                """{"title": "Invoice Jan", "correspondent": "acme", "docDate": "2024-01-15"}""",
                fields = allThree,
                currentFields =
                    mapOf(
                        FieldKeys.TITLE to "Invoice Jan",
                        FieldKeys.CORRESPONDENT to "Acme", // case-insensitive match
                        FieldKeys.DOC_DATE to "2024-01-15",
                    ),
            )
        result shouldBe FieldSuggestion.EMPTY
    }

    @Test
    fun onlyRequestedFieldsAreAccepted() {
        // The reply names three fields, but only correspondent was asked for.
        val result =
            parse(
                """{"title": "New title", "correspondent": "Acme", "docDate": "2024-01-15"}""",
                fields = listOf(spec(FieldKeys.CORRESPONDENT)),
            )
        result shouldBe FieldSuggestion(mapOf(FieldKeys.CORRESPONDENT to "Acme"))
    }

    /** One requested field: what the reply's value for it is read as, or null when it is dropped. */
    @Test
    fun aSingleFieldIsReadOrDroppedByItsType() {
        fun reads(
            name: String,
            body: String,
            field: AiFieldSpec,
            expected: String?,
        ) = withClue(name) { parse(body, listOf(field))[field.def.key] shouldBe expected }

        val correspondent = spec(FieldKeys.CORRESPONDENT, vocabulary = listOf("ACME Corp", "Utility Co"))
        val date = spec(FieldKeys.DOC_DATE)
        val amount = numberField("amount")
        val longTitle = "x".repeat(AiText.MAX_PER_DOCUMENT_CHARS + 1)

        reads("text takes the vocabulary's spelling", """{"correspondent": "acme corp"}""", correspondent, "ACME Corp")
        reads("new text is kept verbatim", """{"correspondent": "Fresh Name"}""", correspondent, "Fresh Name")
        reads("nested text snaps", """{"fields": {"correspondent": "acme corp"}}""", correspondent, "ACME Corp")
        reads("an invalid date is dropped", """{"docDate": "not a date"}""", date, null)
        reads("a spelled-out date is dropped", """{"docDate": "January 15, 2024"}""", date, null)
        reads("a date with month 13 is dropped", """{"docDate": "2024-13-01"}""", date, null)
        reads("a date with day 32 is dropped", """{"docDate": "2024-01-32"}""", date, null)
        reads("a date field drops an off-type answer", """{"fields": {"docDate": "not a date"}}""", date, null)
        reads("an overlong title is dropped", """{"title": "$longTitle"}""", spec(FieldKeys.TITLE), null)
        // A plain integer answers a NUMBER field; the value is read from the nested "fields" object.
        reads("a number field accepts a number", """{"fields": {"amount": "42"}}""", amount, "42")
        // A spelled-out number is off-type for a NUMBER field, so it is dropped.
        reads("a number field drops words", """{"fields": {"amount": "forty-two"}}""", amount, null)
    }
}

/** Parsing/validation behavior for [AiText.parseEditSuggestion]. */
class ParseEditSuggestionTest {
    private fun parse(
        response: String,
        currentFields: Map<String, String> = emptyMap(),
        currentTags: List<String> = emptyList(),
        vocabulary: List<String> = emptyList(),
        fields: List<AiFieldSpec> = emptyList(),
        maxTags: Int = 8,
        maxNewTags: Int = 5,
        tags: Boolean = true,
        tagRemovals: Boolean = true,
    ) = AiText.parseEditSuggestion(
        response,
        AiEditRequest(tags = tags, tagRemovals = tagRemovals),
        TagCaps(max = maxTags, maxNew = maxNewTags),
        currentFields,
        fields,
        currentTags,
        vocabulary,
    )

    @Test
    fun parsesCombinedObject() {
        val result =
            parse(
                """{"add_tags": ["tax", "invoice"], "remove_tags": ["utility"], """ +
                    """"fields": {"title": "Invoice Jan", "correspondent": "Acme", "docDate": "2024-01-15"}}""",
                currentTags = listOf("Utility"),
                vocabulary = listOf("tax", "invoice"),
                fields =
                    listOf(
                        spec(FieldKeys.TITLE),
                        spec(FieldKeys.CORRESPONDENT),
                        spec(FieldKeys.DOC_DATE),
                    ),
            )
        result.addTags shouldContainExactly
            listOf(
                TagSuggestion("tax", isNew = false),
                TagSuggestion("invoice", isNew = false),
            )
        result.removeTags shouldContainExactly listOf("Utility")
        result.metadata shouldBe
            FieldSuggestion(
                mapOf(
                    FieldKeys.TITLE to "Invoice Jan",
                    FieldKeys.CORRESPONDENT to "Acme",
                    FieldKeys.DOC_DATE to "2024-01-15",
                ),
            )
    }

    /** A run that asked for no tag changes gets none, whatever the model answers: only its fields. */
    @Test
    fun tagChangesTheRequestDidNotAskForAreDropped() {
        val response = """{"add_tags": ["invoice"], "remove_tags": ["utility"], "fields": {"title": "Invoice Jan"}}"""

        val fieldsOnly =
            parse(
                response,
                currentTags = listOf("utility"),
                vocabulary = listOf("invoice"),
                fields = listOf(spec(FieldKeys.TITLE)),
                tags = false,
                tagRemovals = false,
            )
        val additionsOnly =
            parse(response, currentTags = listOf("utility"), vocabulary = listOf("invoice"), tagRemovals = false)

        fieldsOnly shouldBe AiEditSuggestion(metadata = FieldSuggestion(mapOf(FieldKeys.TITLE to "Invoice Jan")))
        additionsOnly.addTags shouldContainExactly listOf(TagSuggestion("invoice", isNew = false))
        additionsOnly.removeTags shouldBe emptyList()
    }

    @Test
    fun nonJsonReturnsEmpty() {
        parse("no object here") shouldBe AiEditSuggestion.EMPTY
    }

    @Test
    fun removalsAreRestrictedToCurrentTagsCanonicalizedAndDeduped() {
        val cases =
            listOf(
                "restricted to current tags and canonicalized" to
                    ("""{"remove_tags": ["UTILITY", "not-there"]}""" to listOf("Utility", "Invoice")),
                "deduped case-insensitively" to ("""{"remove_tags": ["utility", "Utility"]}""" to listOf("Utility")),
            )
        for ((name, case) in cases) {
            withClue(name) {
                parse(case.first, currentTags = case.second).removeTags shouldContainExactly
                    listOf("Utility")
            }
        }
    }

    @Test
    fun addTagsAcceptTagsAliasAndCapsNew() {
        val result =
            parse(
                """{"tags": ["n1", "n2", "n3"]}""",
                vocabulary = emptyList(),
                maxNewTags = 2,
            )
        result.addTags shouldContainExactly listOf(TagSuggestion("n1", true), TagSuggestion("n2", true))
    }

    /** Whether a suggested title is kept depends on the field's mode and whether the document has one. */
    @Test
    fun aFieldsModeDecidesWhetherItsValueMayReplaceTheCurrentOne() {
        val suggested = FieldSuggestion(mapOf(FieldKeys.TITLE to "New title"))
        val cases =
            listOf(
                Triple("unfilled mode drops the value when one is present", AiFieldMode.UNFILLED, "Old title") to
                    FieldSuggestion.EMPTY,
                Triple("unfilled mode keeps the value when the current one is blank", AiFieldMode.UNFILLED, null) to
                    suggested,
                Triple("all mode allows an overwrite suggestion", AiFieldMode.ALL, "Old title") to suggested,
            )
        for ((case, expected) in cases) {
            val (name, mode, current) = case
            withClue(name) {
                parse(
                    """{"fields": {"title": "New title"}}""",
                    currentFields = listOfNotNull(current?.let { FieldKeys.TITLE to it }).toMap(),
                    fields = listOf(spec(FieldKeys.TITLE, mode)),
                ).metadata shouldBe expected
            }
        }
    }

    @Test
    fun unrequestedFieldsAreDroppedEvenWhenModelReturnsThem() {
        val result =
            parse(
                """{"fields": {"title": "New title", "correspondent": "Acme", "docDate": "2024-01-15"}}""",
                fields = listOf(spec(FieldKeys.CORRESPONDENT)),
            )
        result.metadata shouldBe FieldSuggestion(mapOf(FieldKeys.CORRESPONDENT to "Acme"))
    }

    @Test
    fun addTagsStillRankExistingBeforeNew() {
        val result =
            parse(
                """{"add_tags": ["newA", "invoice", "newB"]}""",
                vocabulary = listOf("invoice"),
                maxTags = 8,
                maxNewTags = 5,
            )
        result.addTags shouldContainExactly
            listOf(
                TagSuggestion("invoice", isNew = false),
                TagSuggestion("newA", isNew = true),
                TagSuggestion("newB", isNew = true),
            )
    }
}
