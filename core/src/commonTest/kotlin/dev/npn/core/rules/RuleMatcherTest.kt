package dev.npn.core.rules

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlin.test.Test

class RuleMatcherTest {
    private fun rule(
        algorithm: MatchAlgorithm,
        pattern: String,
        field: RuleField = RuleField.Content,
    ) = AutoMatchRule(
        id = "r1",
        name = "test",
        algorithm = algorithm,
        pattern = pattern,
        field = field,
    )

    private fun matches(
        rule: AutoMatchRule,
        text: String?,
    ) = RuleMatcher.compile(rule).matches(text)

    @Test
    fun thePublicMatcherTestsAsTheCompiledRuleDoes() {
        val test = RuleMatcher.matcher(rule(MatchAlgorithm.ANY_WORD, "invoice receipt"))
        test("The invoice arrived") shouldBe true
        test("The invo arrived") shouldBe false
        test(null) shouldBe false
        test("   ") shouldBe false
    }

    @Test
    fun eachAlgorithmMatchesItsOwnWay() {
        val cases =
            listOf(
                // Exact matches a substring, ignoring case.
                Case(MatchAlgorithm.EXACT, "INVOICE", "Monthly invoice", true),
                Case(MatchAlgorithm.EXACT, "receipt", "Monthly invoice", false),
                // Any word matches one whole word.
                Case(MatchAlgorithm.ANY_WORD, "invoice receipt", "The invoice arrived", true),
                Case(MatchAlgorithm.ANY_WORD, "invo receipt", "The invoice arrived", false),
                // All words matches every whole word.
                Case(MatchAlgorithm.ALL_WORDS, "invoice acme", "Invoice from ACME", true),
                Case(MatchAlgorithm.ALL_WORDS, "invoice beta", "Invoice from ACME", false),
                // Regex matches its pattern; one that does not compile matches nothing.
                Case(MatchAlgorithm.REGEX, "\\binv\\d+", "inv123 here", true),
                Case(MatchAlgorithm.REGEX, "\\binv\\d+", "invoice here", false),
                Case(MatchAlgorithm.REGEX, "[invalid", "text", false),
                // Fuzzy matches a similar substring.
                Case(MatchAlgorithm.FUZZY, "electricity", "electrcty bill", true),
                Case(MatchAlgorithm.FUZZY, "electricity", "water bill", false),
                // A blank pattern never matches.
                Case(MatchAlgorithm.EXACT, "   ", "text", false),
                Case(MatchAlgorithm.ANY_WORD, "", "text", false),
            )
        for (case in cases) {
            withClue(case) { matches(rule(case.algorithm, case.pattern), case.text) shouldBe case.matches }
        }
    }

    private data class Case(
        val algorithm: MatchAlgorithm,
        val pattern: String,
        val text: String,
        val matches: Boolean,
    )

    /** A pattern is valid when the matcher can run it: only a regular expression can fail to compile. */
    @Test
    fun onlyARegexThatDoesNotCompileIsInvalid() {
        RuleMatcher.isValidPattern(MatchAlgorithm.REGEX, "inv(oice)?") shouldBe true
        RuleMatcher.isValidPattern(MatchAlgorithm.REGEX, "(") shouldBe false
        RuleMatcher.isValidPattern(MatchAlgorithm.EXACT, "(") shouldBe true
        // Judged trimmed, as compile reads it: the escaped trailing space goes, the backslash dangles.
        RuleMatcher.isValidPattern(MatchAlgorithm.REGEX, "total\\ ") shouldBe false
    }
}
