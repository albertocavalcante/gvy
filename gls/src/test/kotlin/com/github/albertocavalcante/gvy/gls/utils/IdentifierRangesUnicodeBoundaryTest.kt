// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.utils

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdentifierRangesUnicodeBoundaryTest {
    @Test
    fun `an astral identifier prefix cannot be mistaken for a word boundary`() {
        val index = TextIndex("𐐀value")
        assertNull(firstNameOccurrence(index, Range(Position(0, 0), Position(0, 7)), "value"))
    }

    @Test
    fun `an astral identifier suffix cannot be mistaken for a word boundary`() {
        val index = TextIndex("value𐐀")
        assertNull(firstNameOccurrence(index, Range(Position(0, 0), Position(0, 7)), "value"))
    }

    @Test
    fun `a range that starts after a GString shorthand marker contains the name`() {
        val index = TextIndex("\"\$value\"")
        assertEquals(
            Range(Position(0, 2), Position(0, 7)),
            firstNameOccurrence(index, Range(Position(0, 2), Position(0, 7)), "value"),
        )
    }

    @Test
    fun `a range that ends before an adjacent GString interpolation marker contains the name`() {
        val shorthand = TextIndex("\"\$name\$it\"")
        assertEquals(
            Range(Position(0, 2), Position(0, 6)),
            firstNameOccurrence(shorthand, Range(Position(0, 2), Position(0, 6)), "name"),
        )
        val braced = TextIndex("\"\$name\${it}\"")
        assertEquals(
            Range(Position(0, 2), Position(0, 6)),
            firstNameOccurrence(braced, Range(Position(0, 2), Position(0, 6)), "name"),
        )
    }

    @Test
    fun `a range ending at the end of text does not read past the text`() {
        val index = TextIndex("\$value")
        assertEquals(
            Range(Position(0, 1), Position(0, 6)),
            firstNameOccurrence(index, Range(Position(0, 1), Position(0, 6)), "value"),
        )
    }

    @Test
    fun `a dollar inside the searched range still joins an identifier`() {
        val index = TextIndex("x\$value + \$value")
        assertNull(firstNameOccurrence(index, Range(Position(0, 0), Position(0, 17)), "value"))
        val suffix = TextIndex("a\$b")
        assertNull(firstNameOccurrence(suffix, Range(Position(0, 0), Position(0, 3)), "a"))
    }

    @Test
    fun `whitespace beside astral letters remains a real boundary`() {
        val index = TextIndex("𐐀 value 𐐀")
        assertEquals(
            Range(Position(0, 3), Position(0, 8)),
            firstNameOccurrence(index, Range(Position(0, 0), Position(0, 11)), "value"),
        )
    }
}
