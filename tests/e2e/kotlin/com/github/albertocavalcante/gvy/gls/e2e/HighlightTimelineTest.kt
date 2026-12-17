// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.eclipse.lsp4j.SemanticTokensLegend
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HighlightTimelineTest {
    private val uri = "file:///Edit.groovy"
    private val full = Json.parseToJsonElement("""{"data":[0,0,3,0,1]}""")
    private val legend = SemanticTokensLegend(listOf("parameter", "method"), listOf("declaration"))

    @Test
    fun `same length replacement rapid undo and reused versions never revive an old request`() {
        val timeline = HighlightTimeline(uri, legend, null)
        timeline.open("who")
        val old = timeline.issue()
        timeline.change("why")
        val replaced = timeline.issue()
        timeline.change("who")
        for (request in listOf(old, replaced)) {
            assertFailsWith<IllegalArgumentException> { timeline.answer(request, full) }
        }
        val undo = timeline.issue()
        timeline.close()
        timeline.open("who")
        assertFailsWith<IllegalArgumentException> { timeline.answer(undo, full) }
        assertFailsWith<IllegalArgumentException> { timeline.answer(old, full) }
        val fresh = timeline.issue()
        assertNotEquals(old.generation, fresh.generation)
        assertEquals(old.version, fresh.version)
        assertEquals(old.sourceHash, fresh.sourceHash)
        assertEquals("who", timeline.answer(fresh, full).single().text)
        assertFailsWith<IllegalArgumentException> { timeline.answer(fresh, full) }
    }

    @Test
    fun `cancellation and foreign requests cannot consume a current answer`() {
        val first = HighlightTimeline(uri, legend, "utf-16")
        val other = HighlightTimeline(uri, legend, null)
        first.open("who")
        other.open("who")
        val abandoned = first.issue()
        first.cancel(abandoned)
        val pending = first.issue()
        assertFailsWith<IllegalArgumentException> { first.answer(abandoned, full) }
        assertFailsWith<IllegalArgumentException> { first.answer(other.issue(), full) }
        assertTrue(first.answer(pending, JsonNull).isEmpty())
        assertTrue(first.answer(first.issue(), Json.parseToJsonElement("""{"data":[]}""")).isEmpty())
    }

    @Test
    fun `compares named roles across legends and rejects ambiguous legends and lossy numbers`() {
        val reordered = SemanticTokensLegend(legend.tokenTypes.reversed(), legend.tokenModifiers)
        fun decode(types: SemanticTokensLegend, data: String): List<DecodedSemanticToken> {
            val timeline = HighlightTimeline(uri, types, null)
            timeline.open("who")
            return timeline.answer(timeline.issue(), Json.parseToJsonElement("""{"data":[$data]}"""))
        }
        val token = decode(legend, "0,0,3,0,1")
        assertEquals(token, decode(reordered, "0,0,3,1,1"))
        assertNotEquals(token, decode(reordered, "0,0,3,0,1"))
        for (value in listOf("\"0\"", "0.0", "0e0", "2147483648", "-1", "null")) {
            assertFailsWith<IllegalArgumentException> { decode(legend, "0,0,3,$value,1") }
        }
        val duplicate = SemanticTokensLegend(listOf("method", "method"), emptyList())
        assertFailsWith<IllegalArgumentException> { HighlightTimeline(uri, duplicate, null) }
        assertFailsWith<IllegalArgumentException> { HighlightTimeline(uri, legend, "utf-8") }
    }
}
