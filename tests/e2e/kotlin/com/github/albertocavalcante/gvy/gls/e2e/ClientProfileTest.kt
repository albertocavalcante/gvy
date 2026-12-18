// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.testing.client.SCRIPTABLE_SERVER_REQUESTS
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** A recorded copy of the `initialize` capabilities Claude Code 2.1.332 sent on the wire on 2026-12-15. */
private val CAPTURED_CLAUDE_CODE_CAPABILITIES: JsonElement = Json.parseToJsonElement(
    """
    {"workspace":{"configuration":false,"workspaceFolders":false,
    "didChangeWatchedFiles":{"dynamicRegistration":false}},
    "textDocument":{
    "synchronization":{"dynamicRegistration":false,"willSave":false,"willSaveWaitUntil":false,"didSave":true},
    "publishDiagnostics":{"relatedInformation":true,"tagSupport":{"valueSet":[1,2]},"versionSupport":false,
    "codeDescriptionSupport":true,"dataSupport":false},
    "hover":{"dynamicRegistration":false,"contentFormat":["markdown","plaintext"]},
    "definition":{"dynamicRegistration":false,"linkSupport":true},"references":{"dynamicRegistration":false},
    "documentSymbol":{"dynamicRegistration":false,"hierarchicalDocumentSymbolSupport":true},
    "callHierarchy":{"dynamicRegistration":false}},
    "general":{"positionEncodings":["utf-16"]}}
    """.trimIndent(),
)

class ClientProfileTest {
    @TempDir
    lateinit var directory: Path

    private val parser = JacksonScenarioParser()

    @Test
    fun `a scenario selects a profile by its id`() {
        val client = parse("client: { profile: claude-code }\nsteps: [{ initialize: {} }]\n").client

        assertThat(client).isEqualTo(ClientConfig(profile = ClientProfile.CLAUDE_CODE))
    }

    @Test
    fun `an explicit null profile is no profile and still allows replies`() {
        val client = parse(
            "client:\n  profile: null\n  replies:\n    workspace/configuration: { result: [null] }\nsteps: []\n",
        ).client

        assertThat(client?.profile).isNull()
        assertThat(client?.replies).containsOnlyKeys("workspace/configuration")
    }

    @Test
    fun `an unknown profile is rejected and the known ids are listed`() {
        assertThatThrownBy { parse("client: { profile: vim }\nsteps: []\n") }
            .isInstanceOf(ScenarioParseException::class.java)
            .hasStackTraceContaining("vim")
            .hasStackTraceContaining("claude-code")
    }

    @TestFactory
    fun `a profile cannot be combined with replies or declared capabilities`(): List<DynamicTest> = listOf(
        Triple(
            "a scripted reply",
            "client:\n  profile: claude-code\n  replies:\n    workspace/configuration: { result: [null] }\nsteps: []\n",
            "client.replies cannot be declared",
        ),
        Triple(
            "an empty replies map",
            "client: { profile: claude-code, replies: {} }\nsteps: []\n",
            "not even empty",
        ),
        Triple(
            "declared capabilities",
            "client: { profile: claude-code }\nsteps: [{ initialize: { capabilities: { general: {} } } }]\n",
            "initialize steps [1] cannot declare capabilities",
        ),
        Triple(
            "explicit null capabilities",
            "client: { profile: claude-code }\nsteps: [{ initialize: { capabilities: null } }]\n",
            "initialize steps [1] cannot declare capabilities",
        ),
        Triple(
            "capabilities on a later initialize",
            "client: { profile: claude-code }\n" +
                "steps: [{ initialize: {} }, { shutdown: {} }, { initialize: { capabilities: {} } }]\n",
            "initialize steps [3] cannot declare capabilities",
        ),
    ).map { (name, yaml, expected) ->
        dynamicTest(name) {
            assertThatThrownBy { parse(yaml) }
                .isInstanceOf(ScenarioParseException::class.java)
                .hasStackTraceContaining(expected)
        }
    }

    @Test
    fun `the DSL builds the same profile config and rejects the same conflicts`() {
        val yaml = parse("client: { profile: claude-code }\nsteps: []\n").client

        val dsl = scenario {
            name("profile-parity")
            client { profile(ClientProfile.CLAUDE_CODE) }
        }

        assertThat(dsl.scenario.client).isEqualTo(yaml)
        assertThatThrownBy {
            scenario {
                name("profile-and-reply")
                client {
                    profile(ClientProfile.CLAUDE_CODE)
                    replyResult("workspace/configuration", JsonArray(listOf(JsonNull)))
                }
            }
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("client.replies cannot be declared")
        assertThatThrownBy {
            scenario {
                name("profile-and-capabilities")
                client { profile(ClientProfile.CLAUDE_CODE) }
                initialize(capabilities = JsonObject(emptyMap()))
            }
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("cannot declare capabilities")
    }

    @Test
    fun `a profile expands to its capabilities and replies and other scenarios keep their own`() {
        val reply = ClientReply(error = ClientError(-32601, "Unhandled method workspace/configuration"))
        val definition = ClientProfileDefinition(
            capabilities = Json.parseToJsonElement("""{"general":{"positionEncodings":["utf-16"]}}"""),
            replies = mapOf("workspace/configuration" to reply),
        )
        val lookup = { profile: ClientProfile ->
            assertThat(profile).isEqualTo(ClientProfile.CLAUDE_CODE)
            definition
        }
        val profiled = ClientConfig(profile = ClientProfile.CLAUDE_CODE)
        val scripted = ClientConfig(replies = mapOf("workspace/configuration" to ClientReply(result = JsonNull)))
        val declared = JsonObject(mapOf("textDocument" to JsonObject(emptyMap())))

        assertThat(profiled.effectiveReplies(lookup)).isEqualTo(definition.replies)
        assertThat(ScenarioStep.Initialize().effectiveCapabilities(profiled, lookup))
            .isEqualTo(definition.capabilities)
        assertThat(scripted.effectiveReplies(lookup)).isEqualTo(scripted.replies)
        assertThat(ScenarioStep.Initialize().effectiveCapabilities(scripted, lookup)).isNull()
        assertThat(ScenarioStep.Initialize().effectiveCapabilities(null, lookup)).isNull()
        assertThat(ScenarioStep.Initialize(capabilities = declared).effectiveCapabilities(scripted, lookup))
            .isEqualTo(declared)
    }

    @Test
    fun `the claude-code profile sends the captured Claude Code capabilities`() {
        val capabilities = ClientProfiles.definition(ClientProfile.CLAUDE_CODE).capabilities

        assertThat(capabilities).isEqualTo(CAPTURED_CLAUDE_CODE_CAPABILITIES)
        assertThat(dynamicRegistrationValues(capabilities)).isNotEmpty().containsOnly(JsonPrimitive(false))
        val workspace = capabilities.jsonObject.getValue("workspace").jsonObject
        assertThat(workspace["configuration"]).isEqualTo(JsonPrimitive(false))
        assertThat(workspace).doesNotContainKey("applyEdit")
        assertThat(capabilities.jsonObject).doesNotContainKey("window")
    }

    @Test
    fun `the claude-code profile declines every scriptable server request with method not found`() {
        val replies = ClientProfiles.definition(ClientProfile.CLAUDE_CODE).replies

        assertThat(replies.keys).isEqualTo(SCRIPTABLE_SERVER_REQUESTS)
        replies.forEach { (method, reply) ->
            assertThat(reply).isEqualTo(ClientReply(error = ClientError(-32601, "Unhandled method $method")))
        }
    }

    @TestFactory
    fun `invalid profile files are rejected with the file named`(): List<DynamicTest> = listOf(
        Triple("missing capabilities", "replies: {}\n", "capabilities"),
        Triple("capabilities that are not an object", "capabilities: []\nreplies: {}\n", "must be an object"),
        Triple("an unknown key", "capabilities: {}\nreplies: {}\nunexpected: 1\n", "unexpected"),
        Triple(
            "an unscriptable method",
            "capabilities: {}\nreplies:\n  window/typo: { error: { code: -32601, message: m } }\n",
            "window/typo",
        ),
        Triple(
            "a fractional error code",
            "capabilities: {}\nreplies:\n  workspace/configuration: { error: { code: 1.5, message: m } }\n",
            "error.code must be an integer",
        ),
    ).map { (name, yaml, expected) ->
        dynamicTest(name) {
            val caseDirectory = Files.createDirectories(directory.resolve(name.replace(' ', '-')))
            Files.writeString(caseDirectory.resolve(ClientProfile.CLAUDE_CODE.fileName), yaml)

            assertThatThrownBy { ClientProfiles.load(caseDirectory, ClientProfile.CLAUDE_CODE) }
                .isInstanceOf(ScenarioParseException::class.java)
                .hasMessageContaining(caseDirectory.toString())
                .hasStackTraceContaining(expected)
        }
    }

    @Test
    fun `a missing profile file is reported with its path`() {
        assertThatThrownBy { ClientProfiles.load(directory, ClientProfile.CLAUDE_CODE) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining(directory.resolve("claude-code.yaml").toString())
    }

    private fun parse(yaml: String): Scenario = parser.parseScenarioDefinition("name: client-profile\n$yaml").scenario

    private fun dynamicRegistrationValues(node: JsonElement): List<JsonElement> = when (node) {
        is JsonObject -> node.entries.flatMap { (key, value) ->
            if (key == "dynamicRegistration") listOf(value) else dynamicRegistrationValues(value)
        }
        is JsonArray -> node.flatMap(::dynamicRegistrationValues)
        else -> emptyList()
    }
}
