// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class ClientRepliesParserTest {
    private val parser = JacksonScenarioParser()

    @Test
    fun `replies parse as a result of any JSON or an error with code message and optional data`() {
        val client = parse(
            """
            replies:
              window/workDoneProgress/create:
                error: { code: -32601, message: Unhandled method, data: { hint: declined } }
              workspace/configuration:
                result: [null, { section: groovy }]
              client/registerCapability:
                result: null
              workspace/applyEdit:
                error: { code: -32602, message: Invalid params }
            """.trimIndent(),
        )

        assertThat(client?.replies).isEqualTo(
            mapOf(
                "window/workDoneProgress/create" to ClientReply(
                    error = ClientError(
                        -32601,
                        "Unhandled method",
                        JsonObject(mapOf("hint" to JsonPrimitive("declined"))),
                    ),
                ),
                "workspace/configuration" to ClientReply(
                    result = JsonArray(listOf(JsonNull, Json.parseToJsonElement("""{"section":"groovy"}"""))),
                ),
                "client/registerCapability" to ClientReply(result = JsonNull),
                "workspace/applyEdit" to ClientReply(error = ClientError(-32602, "Invalid params")),
            ),
        )
    }

    @Test
    fun `a scenario without client keeps no client config`() {
        assertThat(parse(null)).isNull()
    }

    @TestFactory
    fun `invalid client declarations are rejected at parse time`(): List<DynamicTest> = mapOf(
        "result and error together" to (
            """
            replies:
              workspace/configuration: { result: [], error: { code: -32601, message: m } }
        """ to "exactly one"
            ),
        "neither result nor error" to (
            """
            replies:
              workspace/configuration: {}
        """ to "exactly one"
            ),
        "a fractional error code" to (
            """
            replies:
              workspace/configuration: { error: { code: 1.5, message: m } }
        """ to "must be an integer"
            ),
        "a string error code" to (
            """
            replies:
              workspace/configuration: { error: { code: "7", message: m } }
        """ to "must be an integer"
            ),
        "a missing error code" to (
            """
            replies:
              workspace/configuration: { error: { message: m } }
        """ to "must be an integer"
            ),
        "a missing error message" to (
            """
            replies:
              workspace/configuration: { error: { code: -32601 } }
        """ to "error.message must be a string"
            ),
        "an error that is not an object" to (
            """
            replies:
              workspace/configuration: { error: 5 }
        """ to "error must be an object"
            ),
        "an unknown key in a reply" to (
            """
            replies:
              workspace/configuration: { result: [], unexpected: true }
        """ to "unexpected"
            ),
        "an unknown key in an error" to (
            """
            replies:
              workspace/configuration: { error: { code: 1, message: m, unexpected: true } }
        """ to "unexpected"
            ),
        "an unknown key in client" to (
            """
            unexpected: true
        """ to "unexpected"
            ),
        "a method the client cannot script" to (
            """
            replies:
              window/typo: { error: { code: -32601, message: m } }
        """ to "window/typo"
            ),
        "a method declared twice" to (
            """
            replies:
              workspace/configuration: { result: [] }
              workspace/configuration: { result: [null] }
        """ to "workspace/configuration"
            ),
    ).map { (name, case) ->
        dynamicTest(name) {
            assertThatThrownBy { parse(case.first) }
                .isInstanceOf(ScenarioParseException::class.java)
                .hasStackTraceContaining(case.second)
        }
    }

    @Test
    fun `the DSL builds the same client config as the YAML declaration`() {
        val yaml = parse(
            """
            replies:
              window/workDoneProgress/create:
                error: { code: -32601, message: Unhandled method, data: { hint: declined } }
              workspace/configuration:
                result: [null]
            """.trimIndent(),
        )

        val dsl = scenario {
            name("parity")
            client {
                replyError(
                    "window/workDoneProgress/create",
                    -32601,
                    "Unhandled method",
                    JsonObject(mapOf("hint" to JsonPrimitive("declined"))),
                )
                replyResult("workspace/configuration", JsonArray(listOf(JsonNull)))
            }
        }

        assertThat(dsl.scenario.client).isEqualTo(yaml)
    }

    @Test
    fun `the DSL rejects a method declared twice and an invalid reply`() {
        assertThatThrownBy {
            scenario {
                name("duplicate")
                client {
                    replyResult("workspace/configuration", JsonArray(emptyList()))
                    replyError("workspace/configuration", -32601, "Unhandled method")
                }
            }
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("declared twice")
        assertThatThrownBy {
            scenario {
                name("unknown-method")
                client { replyError("window/typo", -32601, "Unhandled method") }
            }
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("window/typo")
    }

    private fun parse(client: String?): ClientConfig? {
        val block = client?.let { "client:\n" + it.trimIndent().prependIndent("  ") + "\n" }.orEmpty()
        return parser.parseScenarioDefinition("name: client-replies\n${block}steps: []\n").scenario.client
    }
}
