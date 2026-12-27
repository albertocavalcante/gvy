// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RetryTokenIndexTest {
    @Test
    fun `a completed lexer pass is reused only within one parse of the same primary source`() {
        val source = "/* 😀 */ class Uses implements Absent {}"
        val tokens = RetryTokenIndex(source)
        val first = tokens.forSource(source)

        assertTrue(first.isCodeAt(source.indexOf("Absent")))
        assertSame(first, tokens.forSource(source))
        assertNotSame(first, RetryTokenIndex(source).forSource(source))
    }

    @Test
    fun `different text has its own offsets and does not displace the primary index`() {
        val source = "class Uses {}"
        val tokens = RetryTokenIndex(source)
        val first = tokens.forSource(source)
        val shifted = tokens.forSource("// 😀\n$source")

        assertTrue(first.isCodeAt(0))
        assertFalse(shifted.isCodeAt(0))
        assertTrue(shifted.isCodeAt("// 😀\n".length))
        assertSame(first, tokens.forSource(source))
    }

    @Test
    fun `an incomplete lexer pass can be retried`() {
        val source = "def broken = \"unterminated"
        val tokens = RetryTokenIndex(source)
        val first = tokens.forSource(source)

        assertFalse(first.hasCompleteLexicalCoverage)
        assertNotSame(first, tokens.forSource(source))
    }
}
