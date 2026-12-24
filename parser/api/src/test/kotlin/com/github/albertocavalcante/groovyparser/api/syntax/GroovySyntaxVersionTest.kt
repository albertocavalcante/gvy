// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroovySyntaxVersionTest {
    @Test
    fun `a full version parses to its major and minor`() {
        assertEquals(GroovySyntaxVersion(2, 4), GroovySyntaxVersion.parse("2.4.21"))
        assertEquals(GroovySyntaxVersion(4, 0), GroovySyntaxVersion.parse("4.0.33"))
    }

    @Test
    fun `short and pre-release versions parse`() {
        assertEquals(GroovySyntaxVersion(3, 0), GroovySyntaxVersion.parse("3"))
        assertEquals(GroovySyntaxVersion(2, 5), GroovySyntaxVersion.parse("2.5"))
        assertEquals(GroovySyntaxVersion(5, 0), GroovySyntaxVersion.parse("5.0.0-alpha-3"))
        assertEquals(GroovySyntaxVersion(4, 0), GroovySyntaxVersion.parse(" 4.0.0 "))
    }

    @Test
    fun `text that is not a version is rejected`() {
        listOf("", "x", "2.x", "v2.4", "2..4", "-1.0").forEach { text ->
            assertNull(GroovySyntaxVersion.parseOrNull(text), text)
            assertFailsWith<IllegalArgumentException>(text) { GroovySyntaxVersion.parse(text) }
        }
    }

    @Test
    fun `versions order by major then minor`() {
        assertTrue(GroovySyntaxVersion(2, 4) < GroovySyntaxVersion(3, 0))
        assertTrue(GroovySyntaxVersion(2, 10) > GroovySyntaxVersion(2, 9))
        assertTrue(GroovySyntaxVersion.V6_0 > GroovySyntaxVersion.V5_0)
        assertEquals("2.4", GroovySyntaxVersion.V2_4.toString())
    }
}
