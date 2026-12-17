// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Capture quality and recovery quality are separate. A loss of declarations must remain measurable. */
class PackagedHighlightingTest {
    @Test
    fun `compares full replacements undo and reused versions with independent clean opens`() {
        ScenarioExecution(Duration.ofSeconds(240)).run("highlighting") {
            val path = BazelRunfiles.resolveOrThrow(checkNotNull(System.getProperty("groovy.lsp.e2e.highlightCorpus")))
            val corpus = Files.readAllBytes(path)
            assertEquals("fbee329ee0d977b9d68a2debeb87dbe19b420ccc3cf9483137596db9266180f6", highlightHash(corpus))
            val fixtures = Json.parseToJsonElement(corpus.decodeToString()).jsonObject.getValue("fixtures").jsonArray
            val originals = fixtures.associate { fixture ->
                val item = fixture.jsonObject
                val text = item.getValue("source").jsonPrimitive.content
                assertEquals(item.getValue("sourceSha256").jsonPrimitive.content, highlightHash(text.toByteArray()))
                item.getValue("id").jsonPrimitive.content to text
            }
            val valid = originals.getValue("Edit")
            val partial = valid.replace("who.trim()", "who.")
            assertEquals(
                "20ad8b5648cdf82ebcd1ad6eeb8861ad2b3d73f9a717f1ffcce7a0d391ecb805",
                highlightHash(partial.toByteArray()),
            )

            val capture = HighlightReplay()
            val cold = capture.run("original", originals.map { (id, text) -> HighlightBuffer(id, listOf(text)) })
            val broken = capture.run("incomplete", listOf(HighlightBuffer("Edit", listOf(partial)))).single()
            val warm = capture.run(
                "edits",
                listOf(HighlightBuffer("Edit", listOf(valid, partial, valid)), HighlightBuffer("Edit", listOf(valid))),
            )
            assertEquals(7, cold.size)
            assertTrue(cold.all { it.isNotEmpty() })
            assertTrue(broken.isNotEmpty())
            val initial = cold.first()
            assertTrue(initial.any { it.text == "trim" && it.type == "method" })
            assertTrue(broken.none { it.text == "trim" })
            println("Highlight Edit changes ${highlightDelta(warm[0], warm[1], warm[2])}")
            assertEquals(listOf(initial, broken, initial, initial), warm)
        }
    }
}
