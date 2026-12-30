// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import io.mockk.every
import io.mockk.mockk
import org.codenarc.rule.Rule
import org.codenarc.rule.Violation
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Token-aware regression tests ensuring comments and literals never hijack range spans. */
class TokenAwareRuleRangeCalculatorTest {

    @Test
    fun `UnnecessarySetter - skips closing paren inside slashy regex literal`() {
        val sourceLine = "obj.setRegex(/a)b/)"
        val violation = createViolation("UnnecessarySetter", "setRegex(..) can probably be rewritten", sourceLine)

        val range = RuleRangeCalculator.calculateRange(violation, sourceLine)

        assertEquals(4 to sourceLine.length, range)
        assertRangeHighlights(sourceLine, range, "setRegex(/a)b/)")
    }

    @Test
    fun `UnnecessarySemicolon - skips semicolon inside trailing comment`() {
        val sourceLine = "def x = 1; // note;"
        val violation = createViolation("UnnecessarySemicolon", "Semicolon is unnecessary", sourceLine)

        val range = RuleRangeCalculator.calculateRange(violation, sourceLine)

        assertEquals(9 to 10, range)
        assertRangeHighlights(sourceLine, range, ";")
    }

    @Test
    fun `UnnecessaryGString - skips double quotes inside single-quoted string and comments`() {
        val sourceLine = "def a = 'say \"hi\"'; def b = \"ok\""
        val violation = createViolation("UnnecessaryGString", "Unnecessary GString", sourceLine)

        val range = RuleRangeCalculator.calculateRange(violation, sourceLine)

        assertEquals(28 to 32, range)
        assertRangeHighlights(sourceLine, range, "\"ok\"")
    }

    @Test
    fun `SpaceAfterComma - skips comma inside string literal`() {
        val sourceLine = "foo(\"a,b\",x)"
        val violation = createViolation("SpaceAfterComma", "The comma should be followed by a space", sourceLine)

        val range = RuleRangeCalculator.calculateRange(violation, sourceLine)

        assertEquals(9 to 10, range)
        assertRangeHighlights(sourceLine, range, ",")
    }

    @Test
    fun `SpaceBeforeOpeningBrace - skips opening brace inside string literal`() {
        val sourceLine = "def s = \"{\"; if(x){"
        val violation =
            createViolation("SpaceBeforeOpeningBrace", "The opening brace should be preceded by a space", sourceLine)

        val range = RuleRangeCalculator.calculateRange(violation, sourceLine)

        assertEquals(18 to 19, range)
        assertRangeHighlights(sourceLine, range, "{")
    }

    @Test
    fun `SpaceInsideParentheses - skips opening paren inside string literal`() {
        val sourceLine = "def s = \"(\"; foo( x )"
        val violation = createViolation(
            "SpaceInsideParentheses",
            "There should be no space after the opening parenthesis",
            sourceLine,
        )

        val range = RuleRangeCalculator.calculateRange(violation, sourceLine)

        assertEquals(16 to 18, range)
        assertRangeHighlights(sourceLine, range, "( ")
    }

    @Test
    fun `SpaceAroundClosureArrow - skips arrow inside string literal`() {
        val sourceLine = "log(\"a->b\") { it->it }"
        val violation =
            createViolation("SpaceAroundClosureArrow", "There should be a space before the closure arrow", sourceLine)

        val range = RuleRangeCalculator.calculateRange(violation, sourceLine)

        assertEquals(16 to 18, range)
        assertRangeHighlights(sourceLine, range, "->")
    }

    private fun createViolation(ruleName: String, message: String, sourceLine: String): Violation {
        val rule = mockk<Rule>()
        every { rule.name } returns ruleName
        every { rule.priority } returns 2

        val violation = mockk<Violation>()
        every { violation.rule } returns rule
        every { violation.message } returns message
        every { violation.sourceLine } returns sourceLine
        every { violation.lineNumber } returns 1

        return violation
    }

    private fun assertRangeHighlights(sourceLine: String, range: Pair<Int, Int>, expectedText: String) {
        val (start, end) = range
        assert(start >= 0) { "Start position $start is negative" }
        assert(end <= sourceLine.length) { "End position $end exceeds source line length ${sourceLine.length}" }
        assert(start < end) { "Start position $start must be less than end position $end" }
        assertEquals(expectedText, sourceLine.substring(start, end))
    }
}
