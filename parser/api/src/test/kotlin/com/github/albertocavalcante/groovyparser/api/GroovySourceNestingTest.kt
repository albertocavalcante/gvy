// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroovySourceNestingTest {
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
}
