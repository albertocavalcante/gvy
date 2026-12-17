// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class InitializeCapabilitiesSchemaTest {
    @Test
    fun `capability omission remains distinct from an explicit JSON null`() {
        assertThat(parse("{}").capabilities).isNull()
        assertThat(parse("{ capabilities: null }").capabilities).isSameAs(JsonNull)
    }

    @TestFactory
    fun `opaque capability values retain arbitrary protocol keys and invalid shapes`(): List<DynamicTest> = listOf(
        """{"experimental":{"checks":[{"expect":{"snapshot":"opaque-data","unexpected":true}}]}}""",
        "false",
        "[]",
        "\"invalid\"",
    ).map { payload ->
        dynamicTest(payload) {
            assertThat(parse("{ capabilities: $payload }").capabilities)
                .isEqualTo(Json.parseToJsonElement(payload))
        }
    }

    @TestFactory
    fun `the initialize outer schema still rejects unknown fields`(): List<DynamicTest> =
        listOf("{ capabilites: {} }", "{ capabilities: {}, unexpected: true }").map { body ->
            dynamicTest(body) {
                assertThatThrownBy { parse(body) }.isInstanceOf(ScenarioParseException::class.java)
            }
        }

    private fun parse(body: String): ScenarioStep.Initialize = JacksonScenarioParser().parseScenarioDefinition(
        "name: capability-schema\nsteps: [{ initialize: $body }]\n",
    ).scenario.steps.single() as ScenarioStep.Initialize
}
