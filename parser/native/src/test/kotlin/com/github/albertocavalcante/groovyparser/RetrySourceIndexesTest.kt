// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RetrySourceIndexesTest {
    @Test
    fun `diagnostic indexes belong to one parse and one primary text`() {
        val source = "/* 😀 */\r\nnew Missing()"
        val indexes = RetrySourceIndexes(source)
        val primary = indexes.snapshotFor(source)
        indexes.tokensFor(source)
        assertFalse(primary.isInitialized())

        val shifted = indexes.snapshotFor("\n$source").value
        assertFalse(primary.isInitialized())
        assertNotSame(shifted, primary.value)
        assertSame(primary.value, indexes.snapshotFor(source).value)
        assertNotSame(primary.value, RetrySourceIndexes(source).snapshotFor(source).value)
    }

    @Test
    fun `a completed lexer pass is reused only within one parse of the same primary source`() {
        val source = "/* 😀 */ class Uses implements Absent {}"
        val tokens = RetrySourceIndexes(source)
        val first = tokens.tokensFor(source)

        assertTrue(first.isCodeAt(source.indexOf("Absent")))
        assertSame(first, tokens.tokensFor(source))
        assertNotSame(first, RetrySourceIndexes(source).tokensFor(source))
    }

    @Test
    fun `different text has its own offsets and does not displace the primary index`() {
        val source = "class Uses {}"
        val tokens = RetrySourceIndexes(source)
        val first = tokens.tokensFor(source)
        val shifted = tokens.tokensFor("// 😀\n$source")

        assertTrue(first.isCodeAt(0))
        assertFalse(shifted.isCodeAt(0))
        assertTrue(shifted.isCodeAt("// 😀\n".length))
        assertSame(first, tokens.tokensFor(source))
    }

    @Test
    fun `an incomplete lexer pass can be retried`() {
        val source = "def broken = \"unterminated"
        val tokens = RetrySourceIndexes(source)
        val first = tokens.tokensFor(source)

        assertFalse(first.hasCompleteLexicalCoverage)
        assertNotSame(first, tokens.tokensFor(source))
    }
}
