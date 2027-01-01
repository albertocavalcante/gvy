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
    fun `SpaceBeforeOpeningBrace - skips GString interpolation braces and already-spaced braces`() {
        val gstringLine = "stage(\"deploy \${env}\"){ println 1 }"
        val gstringViolation = createViolation(
            "SpaceBeforeOpeningBrace",
            "The opening brace should be preceded by a space",
            gstringLine,
        )
        val gstringRange = RuleRangeCalculator.calculateRange(gstringViolation, gstringLine)
        assertEquals(22 to 23, gstringRange)
        assertRangeHighlights(gstringLine, gstringRange, "{")

        val multiBraceLine = "xs.each { x -> if (x > 0){ println x } }"
        val multiBraceViolation = createViolation(
            "SpaceBeforeOpeningBrace",
            "The opening brace should be preceded by a space",
            multiBraceLine,
        )
        val multiBraceRange = RuleRangeCalculator.calculateRange(multiBraceViolation, multiBraceLine)
        assertEquals(25 to 26, multiBraceRange)
        assertRangeHighlights(multiBraceLine, multiBraceRange, "{")

        val dollarSlashyLine = "stage \$/hello \${env}/\${ println 1 }"
        val dollarSlashyViolation = createViolation(
            "SpaceBeforeOpeningBrace",
            "The opening brace should be preceded by a space",
            dollarSlashyLine,
        )
        val dollarSlashyRange = RuleRangeCalculator.calculateRange(dollarSlashyViolation, dollarSlashyLine)
        assertEquals(22 to 23, dollarSlashyRange)
        assertRangeHighlights(dollarSlashyLine, dollarSlashyRange, "{")

        val onlyInterpolation = "stage(\"deploy \${env}\")"
        val onlyInterpolationViolation = createViolation(
            "SpaceBeforeOpeningBrace",
            "The opening brace should be preceded by a space",
            onlyInterpolation,
        )
        assertRangeHighlights(
            onlyInterpolation,
            RuleRangeCalculator.calculateRange(onlyInterpolationViolation, onlyInterpolation),
            "stage",
        )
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

    @Test
    fun `UnnecessaryDefInVariableDeclaration - targets typed variable def rather than method or untyped def`() {
        val inMethod = "def run() { def String x = '1'; x }"
        val inMethodViolation = createViolation(
            "UnnecessaryDefInVariableDeclaration",
            "The def keyword is unneeded when a variable is declared with a type",
            inMethod,
        )
        val inMethodRange = RuleRangeCalculator.calculateRange(inMethodViolation, inMethod)
        assertEquals(12 to 15, inMethodRange)
        assertRangeHighlights(inMethod, inMethodRange, "def")

        val afterString = "def x = \"def\"; def String y = '1'"
        val afterStringViolation = createViolation(
            "UnnecessaryDefInVariableDeclaration",
            "The def keyword is unneeded when a variable is declared with a type",
            afterString,
        )
        val afterStringRange = RuleRangeCalculator.calculateRange(afterStringViolation, afterString)
        assertEquals(15 to 18, afterStringRange)
        assertRangeHighlights(afterString, afterStringRange, "def")

        val afterLog = "log.info('def'); def String x = 'a'"
        val afterLogViolation = createViolation(
            "UnnecessaryDefInVariableDeclaration",
            "The def keyword is unneeded when a variable is declared with a type",
            afterLog,
        )
        val afterLogRange = RuleRangeCalculator.calculateRange(afterLogViolation, afterLog)
        assertEquals(17 to 20, afterLogRange)
        assertRangeHighlights(afterLog, afterLogRange, "def")

        val afterForIn = "for (def x in items) { def String y = x }"
        val afterForInViolation = createViolation(
            "UnnecessaryDefInVariableDeclaration",
            "The def keyword is unneeded when a variable is declared with a type",
            afterForIn,
        )
        val afterForInRange = RuleRangeCalculator.calculateRange(afterForInViolation, afterForIn)
        assertEquals(23 to 26, afterForInRange)
        assertRangeHighlights(afterForIn, afterForInRange, "def")

        val afterFinal = "def a = 1; final def b = 2"
        val afterFinalViolation = createViolation(
            "UnnecessaryDefInVariableDeclaration",
            "The def keyword is unneeded when a variable is marked final",
            afterFinal,
        )
        val afterFinalRange = RuleRangeCalculator.calculateRange(afterFinalViolation, afterFinal)
        assertEquals(17 to 20, afterFinalRange)
        assertRangeHighlights(afterFinal, afterFinalRange, "def")
    }

    @Test
    fun `UnnecessaryDefInMethodDeclaration and FieldDeclaration - target only the unnecessary def`() {
        val methods = "def foo() {}; def String bar() { '' }"
        val methodViolation = createViolation(
            "UnnecessaryDefInMethodDeclaration",
            "The def keyword is unneeded when a method specifies a return type",
            methods,
        )
        assertEquals(14 to 17, RuleRangeCalculator.calculateRange(methodViolation, methods))

        val ctor = "class Foo { def Foo() {} }"
        val ctorViolation = createViolation(
            "UnnecessaryDefInMethodDeclaration",
            "The def keyword is unneeded on constructors",
            ctor,
        )
        assertEquals(12 to 15, RuleRangeCalculator.calculateRange(ctorViolation, ctor))

        val fields = "class A { def x = 1; private def y = 2 }"
        val fieldViolation = createViolation(
            "UnnecessaryDefInFieldDeclaration",
            "The def keyword is unneeded when a field is marked private",
            fields,
        )
        assertEquals(29 to 32, RuleRangeCalculator.calculateRange(fieldViolation, fields))
    }

    @Test
    fun `UnnecessaryPublicModifier - skips string literals, member access, and non-matching declarations`() {
        val afterString = "String scope = 'public'; public void foo() {}"
        val stringViolation = createViolation(
            "UnnecessaryPublicModifier",
            "The public keyword is unnecessary for methods",
            afterString,
        )
        val stringRange = RuleRangeCalculator.calculateRange(stringViolation, afterString)
        assertEquals(25 to 31, stringRange)
        assertRangeHighlights(afterString, stringRange, "public")

        val afterMember = "obj.public = 1; public void foo() {}"
        val memberViolation = createViolation(
            "UnnecessaryPublicModifier",
            "The public keyword is unnecessary for methods",
            afterMember,
        )
        val memberRange = RuleRangeCalculator.calculateRange(memberViolation, afterMember)
        assertEquals(16 to 22, memberRange)
        assertRangeHighlights(afterMember, memberRange, "public")

        val fieldAndMethod = "public String x = 'a'; public void foo() {}"
        val methodViolation = createViolation(
            "UnnecessaryPublicModifier",
            "The public keyword is unnecessary for methods",
            fieldAndMethod,
        )
        val methodRange = RuleRangeCalculator.calculateRange(methodViolation, fieldAndMethod)
        assertEquals(23 to 29, methodRange)
        assertRangeHighlights(fieldAndMethod, methodRange, "public")
    }

    @Test
    fun `UnnecessaryGString - matches escaped unicode literal and never falls back to an unrelated string`() {
        val hintLine = "def hint = 'Run \"build\" first'; def target = \"build\""
        val hintViolation = createViolation(
            "UnnecessaryGString",
            "The String 'build' can be wrapped in single quotes instead of double quotes",
            hintLine,
        )
        val hintRange = RuleRangeCalculator.calculateRange(hintViolation, hintLine)
        assertEquals(45 to 52, hintRange)
        assertRangeHighlights(hintLine, hintRange, "\"build\"")

        val unicodeLine = "println \"\${name}: \" + \"caf\\u00e9\""
        val unicodeViolation = createViolation(
            "UnnecessaryGString",
            "The String 'caf\u00e9' can be wrapped in single quotes instead of double quotes",
            unicodeLine,
        )
        val unicodeRange = RuleRangeCalculator.calculateRange(unicodeViolation, unicodeLine)
        assertEquals(22 to unicodeLine.length, unicodeRange)
        assertRangeHighlights(unicodeLine, unicodeRange, "\"caf\\u00e9\"")

        val unmatchedViolation = createViolation(
            "UnnecessaryGString",
            "The String 'absent' can be wrapped in single quotes instead of double quotes",
            unicodeLine,
        )
        val unmatchedRange = RuleRangeCalculator.calculateRange(unmatchedViolation, unicodeLine)
        assertEquals(0 to 7, unmatchedRange)
        assertRangeHighlights(unicodeLine, unmatchedRange, "println")
    }

    @Test
    fun `UnnecessaryDefInVariableDeclaration - handles qualified annotations and non-annotation parens`() {
        val qualifiedAnnotation = "def a = 1; final @java.lang.Deprecated def x = 1"
        val qualifiedViolation = createViolation(
            "UnnecessaryDefInVariableDeclaration",
            "The def keyword is unneeded when a variable is marked final",
            qualifiedAnnotation,
        )
        val qualifiedRange = RuleRangeCalculator.calculateRange(qualifiedViolation, qualifiedAnnotation)
        assertEquals(39 to 42, qualifiedRange)
        assertRangeHighlights(qualifiedAnnotation, qualifiedRange, "def")

        val afterParenBlock = "synchronized (lock) { def x = 1 }; def String y = '1'"
        val parenViolation = createViolation(
            "UnnecessaryDefInVariableDeclaration",
            "The def keyword is unneeded when a variable is declared with a type",
            afterParenBlock,
        )
        val parenRange = RuleRangeCalculator.calculateRange(parenViolation, afterParenBlock)
        assertEquals(35 to 38, parenRange)
        assertRangeHighlights(afterParenBlock, parenRange, "def")
    }
}
