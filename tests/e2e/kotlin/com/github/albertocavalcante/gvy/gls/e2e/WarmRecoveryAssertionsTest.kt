// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class WarmRecoveryAssertionsTest {
    private val fixture = ColdRecoveryFixture("V2", malformed = true, newline = "\n")
    private val currentName = fixture.before

    @Test
    fun `outline rejects a prior top level class alongside the current anchor`() {
        val result = outline(currentSymbol(), symbol("BeforeV1"))
        assertFailsWith<AssertionError> {
            WarmRecoveryAssertions.outline(result, fixture, currentName, setOf("BeforeV1"))
        }
    }

    @Test
    fun `outline rejects a prior enum marker nested under children`() {
        val nested = symbol("OrderStatus", symbol("NEXT_V1"))
        val result = outline(currentSymbol(), nested)
        assertFailsWith<AssertionError> {
            WarmRecoveryAssertions.outline(result, fixture, currentName, setOf("NEXT_V1"))
        }
    }

    @Test
    fun `stale only outline is not classified as the known missing anchor failure`() {
        val staleOnly = listOf(
            outline(symbol("BeforeV1")),
            outline(symbol("OrderStatus", symbol("NEXT_V1"))),
        )
        val missing = Xfail(
            issue = 2082,
            reason = "missing current outline",
            match = "recovery: missing outline class $currentName",
        )
        staleOnly.forEach { result ->
            val failure = assertFailsWith<AssertionError> {
                WarmRecoveryAssertions.outline(result, fixture, currentName, setOf("BeforeV1", "NEXT_V1"))
            }
            assertIs<XfailDecision.Unexpected>(XfailOutcome.classify(missing, "warm", failure))
        }
    }

    @Test
    fun `outline allows unrelated current or synthesized names`() {
        val nested = symbol("OrderStatus", symbol("NEXT_V2"), symbol("synthetic"))
        WarmRecoveryAssertions.outline(
            outline(currentSymbol(), nested, symbol("Other")),
            fixture,
            currentName,
            setOf("BeforeV1", "NEXT_V1"),
        )
    }

    @Test
    fun `outline treats malformed names and children as fatal data`() {
        val malformed = listOf(
            """{"name":12}""",
            """{"children":[]}""",
            """{"name":"OrderStatus","children":{}}""",
            """{"name":"OrderStatus","children":[null]}""",
        )
        malformed.forEach { bad ->
            assertFailsWith<Exception> {
                WarmRecoveryAssertions.outline(outline(currentSymbol(), bad), fixture, currentName, emptySet())
            }
        }
    }

    @Test
    fun `outline rejects malformed required fields before classifying a missing anchor`() {
        val validRange = JsonBridge.toJsonElement(fixture.declarationRange(currentName))
        val reversed = """{"start":{"line":6,"character":4},"end":{"line":6,"character":1}}"""
        val outOfSource = """{"start":{"line":999,"character":0},"end":{"line":999,"character":1}}"""
        val outsideLine = """{"start":{"line":6,"character":999},"end":{"line":6,"character":999}}"""
        val outsideSelection = """{"start":{"line":0,"character":0},"end":{"line":0,"character":1}}"""
        val invalidPosition = """{"start":{"line":"6","character":0},"end":{"line":6,"character":1}}"""
        val malformed = listOf(
            """{"name":"Other","range":$validRange,"selectionRange":$validRange}""",
            """{"name":"Other","kind":5,"selectionRange":$validRange}""",
            """{"name":"Other","kind":5,"range":$validRange}""",
            """{"name":"Other","kind":"5","range":$validRange,"selectionRange":$validRange}""",
            """{"name":"Other","kind":5,"range":$invalidPosition,"selectionRange":$validRange}""",
            """{"name":"Other","kind":5,"range":$reversed,"selectionRange":$validRange}""",
            """{"name":"Other","kind":5,"range":$outOfSource,"selectionRange":$validRange}""",
            """{"name":"Other","kind":5,"range":$outsideLine,"selectionRange":$validRange}""",
            """{"name":"Other","kind":5,"range":$validRange,"selectionRange":$reversed}""",
            """{"name":"Other","kind":5,"range":$validRange,"selectionRange":$outsideSelection}""",
        )
        malformed.forEach { bad ->
            listOf(outline(bad), outline(currentSymbol(), bad)).forEach { result ->
                assertFailsWith<Exception> {
                    WarmRecoveryAssertions.outline(result, fixture, currentName, emptySet())
                }
            }
        }
    }

    @Test
    fun `null and empty outline retain the named missing result`() {
        listOf(JsonNull, outline()).forEach { result ->
            val error = assertFailsWith<AssertionError> {
                WarmRecoveryAssertions.outline(result, fixture, currentName, setOf("BeforeV1"))
            }
            assertEquals("recovery: missing outline class $currentName", error.message)
        }
    }

    @Test
    fun `completion must include this revision and reject a previous enum marker`() {
        val old = items("NEW", "PAID", "SHIPPED", "CANCELLED", "NEXT_V1")
        assertFailsWith<AssertionError> {
            WarmRecoveryAssertions.completion(old, "NEXT_V2", setOf("NEXT_V1"), prefix = false)
        }
        val leaked = items("NEW", "PAID", "SHIPPED", "CANCELLED", "NEXT_V1", "NEXT_V2")
        assertFailsWith<AssertionError> {
            WarmRecoveryAssertions.completion(leaked, "NEXT_V2", setOf("NEXT_V1"), prefix = false)
        }
        WarmRecoveryAssertions.completion(
            items("NEW", "PAID", "SHIPPED", "CANCELLED", "NEXT_V2"),
            "NEXT_V2",
            setOf("NEXT_V1"),
            prefix = false,
        )
    }

    @Test
    fun `prefix completion requires current N members without banning legitimate extra items`() {
        WarmRecoveryAssertions.completion(items("NEW", "NEXT_V3", "name"), "NEXT_V3", emptySet(), prefix = true)
        assertFailsWith<AssertionError> {
            WarmRecoveryAssertions.completion(items("NEW"), "NEXT_V3", emptySet(), prefix = true)
        }
    }

    @Test
    fun `successful null completion is a named product assertion`() {
        assertFailsWith<AssertionError> {
            WarmRecoveryAssertions.completion(JsonNull, "NEXT_V2", emptySet(), prefix = false)
        }
    }

    private fun items(vararg labels: String) = Json.parseToJsonElement(
        labels.joinToString(prefix = "[", postfix = "]") { """{"label":"$it"}""" },
    )

    private fun outline(vararg symbols: String) =
        Json.parseToJsonElement(symbols.joinToString(prefix = "[", postfix = "]"))

    private fun currentSymbol(): String {
        val range = JsonBridge.toJsonElement(fixture.declarationRange(currentName))
        return """{"name":"$currentName","kind":5,"range":$range,"selectionRange":$range}"""
    }

    private fun symbol(name: String, vararg children: String): String {
        val range = JsonBridge.toJsonElement(fixture.declarationRange(currentName))
        val nested = if (children.isEmpty()) "" else children.joinToString(prefix = ""","children":[""", postfix = "]")
        return """{"name":"$name","kind":5,"range":$range,"selectionRange":$range$nested}"""
    }
}
