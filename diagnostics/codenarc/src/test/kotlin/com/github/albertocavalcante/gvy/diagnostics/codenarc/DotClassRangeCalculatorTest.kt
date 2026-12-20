// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codenarc.rule.Violation
import org.codenarc.rule.unnecessary.UnnecessaryDotClassRule
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class DotClassRangeCalculatorTest {
    @Test
    fun `UnnecessaryDotClass - covers the full literal named by CodeNarc`() {
        val cases = listOf(
            "def c = String.class" to "String.class",
            "    def c = java.util.Map.Entry.class" to "java.util.Map.Entry.class",
            "foo.classLoader; Integer.class; String.class" to "String.class",
            "println 'String.class'; String.class" to "String.class",
            "MyString.class; String.classLoader; String.class" to "String.class",
            "obj.@String.class; String.class" to "String.class",
            "obj.&String.class; String.class" to "String.class",
            "obj::String.class; String.class" to "String.class",
        )
        for ((sourceLine, literal) in cases) {
            val message = "$literal can be rewritten as ${literal.removeSuffix(".class")}"
            val violation = createViolation(message, sourceLine.trim())

            val range = RuleRangeCalculator.calculateRangeInSource(violation, sourceLine)

            val start = sourceLine.lastIndexOf(literal)
            assertEquals(start to start + literal.length, range, sourceLine)
        }
    }

    @Test
    fun `UnnecessaryDotClass - does not guess when a literal has no unique code match`() {
        val cases = listOf(
            "String.class; String.class",
            "OtherString.class",
            "foo.String.class",
            "obj.@String.class",
            "obj.&String.class",
            "obj::String.class",
            "String.classLoader",
            "// String.class",
            "'String.class'",
        )
        for (sourceLine in cases) {
            val violation =
                createViolation("String.class can be rewritten as String", sourceLine)

            val range = RuleRangeCalculator.calculateRangeInSource(violation, sourceLine)

            assertEquals(range.first, range.second, sourceLine)
        }
    }

    private fun createViolation(message: String, sourceLine: String) = Violation().apply {
        rule = UnnecessaryDotClassRule()
        lineNumber = 1
        this.message = message
        this.sourceLine = sourceLine
    }
}
