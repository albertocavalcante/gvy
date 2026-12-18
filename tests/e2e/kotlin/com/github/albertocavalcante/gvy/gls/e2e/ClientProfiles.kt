// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.testing.client.SCRIPTABLE_SERVER_REQUESTS
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * A recorded real client that a scenario selects with `client: { profile: <id> }`.
 *
 * Each profile is one documented file, `client-profiles/<id>.yaml`, next to the scenario directory.
 */
enum class ClientProfile(private val id: String) {
    /** Claude Code's LSP client: no dynamic registration, no configuration or progress, -32601 for the rest. */
    CLAUDE_CODE("claude-code"),
    ;

    val fileName: String get() = "$id.yaml"

    /** The scenario spelling; the parser reads enums through `toString`. */
    override fun toString(): String = id
}

/** The contents of a profile file: the `initialize` capabilities and the replies to server requests. */
data class ClientProfileDefinition(val capabilities: JsonElement, val replies: Map<String, ClientReply>) {
    init {
        require(capabilities is JsonObject) { "A client profile's capabilities must be an object" }
        val unknown = replies.keys - SCRIPTABLE_SERVER_REQUESTS
        require(unknown.isEmpty()) {
            "A client profile cannot script $unknown; scriptable methods: ${SCRIPTABLE_SERVER_REQUESTS.sorted()}"
        }
    }
}

/** Reads profile files from `client-profiles/` beside the scenario directory, once per test JVM. */
object ClientProfiles {
    const val DIRECTORY = "client-profiles"

    private val loaded = ConcurrentHashMap<ClientProfile, ClientProfileDefinition>()

    fun definition(profile: ClientProfile): ClientProfileDefinition = loaded.computeIfAbsent(profile) {
        load(Path.of(resolveScenarioDir()).resolveSibling(DIRECTORY), it)
    }

    fun load(directory: Path, profile: ClientProfile): ClientProfileDefinition {
        val file = directory.resolve(profile.fileName)
        require(Files.isRegularFile(file)) { "Client profile '$profile' has no file at $file" }
        return try {
            JacksonScenarioParser().parseClientProfile(Files.readString(file))
        } catch (e: ScenarioParseException) {
            throw ScenarioParseException("Client profile '$profile' in $file is invalid", e)
        }
    }
}

/** The replies the harness client gives: the profile's when the scenario names one, otherwise its own. */
internal fun ClientConfig.effectiveReplies(
    definitionOf: (ClientProfile) -> ClientProfileDefinition = ClientProfiles::definition,
): Map<String, ClientReply> = profile?.let { definitionOf(it).replies } ?: replies

/**
 * The capabilities `initialize` sends: the step's own, else the profile's, else null for the harness default.
 * [Scenario] rejects a step that declares capabilities under a profile, so at most one source is present.
 */
internal fun ScenarioStep.Initialize.effectiveCapabilities(
    client: ClientConfig?,
    definitionOf: (ClientProfile) -> ClientProfileDefinition = ClientProfiles::definition,
): JsonElement? = capabilities ?: client?.profile?.let { definitionOf(it).capabilities }
