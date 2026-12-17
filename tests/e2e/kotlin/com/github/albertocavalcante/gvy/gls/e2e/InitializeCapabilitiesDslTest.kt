// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class InitializeCapabilitiesDslTest {
    @Test
    fun `each initialize snapshots nested capability maps and arrays at the DSL call`() {
        val symbols = linkedMapOf<String, JsonElement>("hierarchicalDocumentSymbolSupport" to JsonPrimitive(false))
        val encodings = mutableListOf<JsonElement>(JsonPrimitive("utf-16"))
        val profile = JsonObject(
            mapOf(
                "textDocument" to JsonObject(mapOf("documentSymbol" to JsonObject(symbols))),
                "general" to JsonObject(mapOf("positionEncodings" to JsonArray(encodings))),
            ),
        )
        val builder = ScenarioBuilder().apply { name("capability-snapshots") }

        builder.initialize(capabilities = profile)
        symbols["hierarchicalDocumentSymbolSupport"] = JsonPrimitive(true)
        encodings += JsonPrimitive("utf-8")
        builder.initialize(capabilities = profile)
        symbols.clear()
        encodings.clear()

        val steps = builder.build().scenario.steps.filterIsInstance<ScenarioStep.Initialize>()
        assertThat(steps.map { it.capabilities }).containsExactly(
            Json.parseToJsonElement(
                """{"textDocument":{"documentSymbol":{"hierarchicalDocumentSymbolSupport":false}},""" +
                    """"general":{"positionEncodings":["utf-16"]}}""",
            ),
            Json.parseToJsonElement(
                """{"textDocument":{"documentSymbol":{"hierarchicalDocumentSymbolSupport":true}},""" +
                    """"general":{"positionEncodings":["utf-16","utf-8"]}}""",
            ),
        )
    }

    @Test
    fun `initialize also snapshots caller owned initialization option values`() {
        val values = mutableListOf<JsonElement>(JsonPrimitive("initial"))
        val options = JsonObject(mapOf("custom" to JsonArray(values)))
        val builder = ScenarioBuilder().apply {
            name("option-snapshot")
            initialize(initializationOptions = options)
        }

        values.clear()

        val step = builder.build().scenario.steps.single() as ScenarioStep.Initialize
        assertThat(step.initializationOptions).isEqualTo(Json.parseToJsonElement("""{"custom":["initial"]}"""))
    }

    @Test
    fun `the DSL preserves capability omission and explicit null`() {
        val definition = scenario {
            name("null-capabilities")
            initialize()
            initialize(capabilities = JsonNull)
        }

        val steps = definition.scenario.steps.filterIsInstance<ScenarioStep.Initialize>()
        assertThat(steps.first().capabilities).isNull()
        assertThat(steps.last().capabilities).isSameAs(JsonNull)
    }
}
