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
        fun matches(
            algorithm: MatchAlgorithm,
            pattern: String,
            text: String,
            expected: Boolean,
        ) = withClue("$algorithm \"$pattern\" in \"$text\"") {
            RuleMatcher.compile(rule(algorithm, pattern)).matches(text) shouldBe expected
        }

        // Exact matches a substring, ignoring case.
        matches(MatchAlgorithm.EXACT, "INVOICE", "Monthly invoice", true)
        matches(MatchAlgorithm.EXACT, "receipt", "Monthly invoice", false)
        // Any word matches one whole word.
        matches(MatchAlgorithm.ANY_WORD, "invoice receipt", "The invoice arrived", true)
        matches(MatchAlgorithm.ANY_WORD, "invo receipt", "The invoice arrived", false)
        // All words matches every whole word.
        matches(MatchAlgorithm.ALL_WORDS, "invoice acme", "Invoice from ACME", true)
        matches(MatchAlgorithm.ALL_WORDS, "invoice beta", "Invoice from ACME", false)
        // Regex matches its pattern; one that does not compile matches nothing.
        matches(MatchAlgorithm.REGEX, "\\binv\\d+", "inv123 here", true)
        matches(MatchAlgorithm.REGEX, "\\binv\\d+", "invoice here", false)
        matches(MatchAlgorithm.REGEX, "[invalid", "text", false)
        // Fuzzy matches a similar substring.
        matches(MatchAlgorithm.FUZZY, "electricity", "electrcty bill", true)
        matches(MatchAlgorithm.FUZZY, "electricity", "water bill", false)
        // A blank pattern never matches.
        matches(MatchAlgorithm.EXACT, "   ", "text", false)
        matches(MatchAlgorithm.ANY_WORD, "", "text", false)
    }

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
