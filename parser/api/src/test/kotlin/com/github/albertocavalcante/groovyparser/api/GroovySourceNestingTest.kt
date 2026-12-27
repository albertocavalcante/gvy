// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroovySourceNestingTest {
    @Test
    fun `safe index and adjacent interpolations preserve the surrounding depth`() {
        val source = "items?[\"\${a()}\${b()}\"].size()"

        assertEquals(3, GroovySourceNesting.maxDepth(source))
        val scan = GroovySourceNesting.scan(source, limit = 2)
        assertEquals(GroovySourceNesting.Position(1, source.indexOf('(')), scan.exceededAt)
    }

    @Test
    fun `counts braces, parentheses and brackets`() {
        assertEquals(3, GroovySourceNesting.scan("a { b( c[1] ) }").maxDepth)
    }

    @Test
    fun `brackets in strings and comments do not count`() {
        val source = "x = 'a {{{{ ((( [[[' // {{{{\n/* {{{{ */ y { }"

        assertEquals(1, GroovySourceNesting.scan(source).maxDepth)
    }

    @Test
    fun `GString interpolation counts`() {
        assertEquals(1001, GroovySourceNesting.scan("x = \"\${" + "(".repeat(1000) + ")".repeat(1000) + "}\"").maxDepth)
    }

    @Test
    fun `reports where the limit is first exceeded`() {
        val scan = GroovySourceNesting.scan("a {\n  b {\n    c {\n    }\n  }\n}", limit = 2)

        val at = assertNotNull(scan.exceededAt)
        assertEquals(3, at.line)
        assertEquals(6, at.column)
        assertEquals(3, scan.maxDepth)
    }

    @Test
    fun `no position when the limit is not exceeded`() {
        assertNull(GroovySourceNesting.scan("a { b { } }", limit = 2).exceededAt)
    }

    @Test
    fun `a lexer error is reported and not thrown`() {
        val scan = GroovySourceNesting.scan("a { 'unterminated")

        assertNotNull(scan.lexError)
    }

    @Test
    fun `stops at the limit instead of scanning the rest`() {
        val scan = GroovySourceNesting.scan("{".repeat(100_000), limit = 10)

        assertTrue(scan.maxDepth in 11..12, "scanned to depth ${scan.maxDepth}")
    }

    @Test
    fun `the column counts UTF-16 units, not code points`() {
        val scan = GroovySourceNesting.scan("x = \"😀😀\"; a { b { } }", limit = 1)

        // two emoji are 4 UTF-16 units but 2 code points: `b {` opens at index 17 of the line
        assertEquals(GroovySourceNesting.Position(1, "x = \"😀😀\"; a { b ".length), scan.exceededAt)
    }

    @Test
    fun `a long scan calls the cancellation check and can be abandoned`() {
        var calls = 0

        assertFailsWith<IllegalStateException> {
            GroovySourceNesting.scan("a;".repeat(10_000)) {
                calls++
                check(calls < 3) { "cancelled" }
            }
        }
        assertEquals(3, calls)
    }

    @Test
    fun `mid-typing input never throws from the scan`() {
        val inputs = listOf(
            // the e2e jenkins-completion trigger: a newline inside an unclosed GString interpolation
            "node {\n    echo \"Build #\${current\n}\n",
            "steps {\n    echo \"Building: \${env\n}\n",
            "sh \"echo \${x\n",
            "def s = '\n",
            "def s = \"\n",
            "\"\"\"abc",
            "def r = /unterminated slashy\n",
            "def r = \$/ no end",
            "def a = \\",
            "def a = `",
            "pipeline { stage('x') { steps { sh \"\${env.\n",
            "'\n'\n\"\n",
        )

        for (input in inputs) {
            val scan = GroovySourceNesting.scan(input, limit = 100)

            assertNull(scan.exceededAt, "input: ${input.replace("\n", "\\n")}")
        }
    }

    @Test
    fun `an unlexable text is reported as data once the lexer fails`() {
        val scan = GroovySourceNesting.scan("a { b {\n def s = '\n")

        assertNotNull(scan.lexError)
        assertEquals(2, scan.maxDepth, "the depth before the failure is kept")
    }
}
