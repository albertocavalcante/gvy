// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.internal.SourceSnapshot
import com.github.albertocavalcante.nativeapi.ParserPosition
import com.github.albertocavalcante.nativeapi.ParserRange
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SourceSnapshotTest {
    @Test
    fun `LF-only compiler offsets map to editor lines after a bare CR`() {
        val source = SourceSnapshot("def a = 1\rdef b = )")
        val start = source.compilerOffset(1, 19)
        val end = source.compilerOffset(1, 20)
        assertEquals(18, start)
        assertEquals(19, end)
        assertEquals(ParserRange(ParserPosition(1, 8), ParserPosition(1, 9)), source.range(start, end))
    }

    @Test
    fun `compiler EOF after a trailing bare CR maps to the empty editor line`() {
        val source = SourceSnapshot("def a =\r")
        val end = source.compilerOffset(1, 9)
        assertEquals(8, end)
        assertEquals(8, source.compilerOffsetOrNull(1, 9))
        assertEquals(ParserPosition(1, 0), source.position(end))
    }

    @Test
    fun `editor positions count UTF-16 units and clamp within CRLF`() {
        val source = SourceSnapshot("😀\r\nX\r😀Y")
        assertEquals(ParserPosition(0, 2), source.position(3))
        assertEquals(ParserPosition(1, 0), source.position(4))
        assertEquals(ParserPosition(2, 2), source.position(8))
    }
}
