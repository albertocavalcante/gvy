// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonSubTypes.Type
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeInfo.As
import com.fasterxml.jackson.annotation.JsonTypeInfo.Id
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.TreeNode
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.deser.std.StdDeserializer
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.NumericNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.ValueNode
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.github.albertocavalcante.gvy.gls.testing.client.SCRIPTABLE_SERVER_REQUESTS
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Custom Jackson deserializer for kotlinx.serialization.json.JsonElement.
 * Bridges YAML/JSON parsing (Jackson) with runtime operations (kotlinx.serialization).
 *
 * TODO: Remove this bridge when kotlinx.serialization adds official YAML support.
 *       Track: https://github.com/Kotlin/kotlinx.serialization/issues/1836
 */
class JsonElementDeserializer : StdDeserializer<JsonElement>(JsonElement::class.java) {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): JsonElement =
        treeNodeToJsonElement(p.codec.readTree(p))

    override fun getNullValue(ctxt: DeserializationContext): JsonElement = JsonNull

    private fun treeNodeToJsonElement(node: TreeNode): JsonElement = when (node) {
        is ObjectNode -> JsonObject(
            node.properties().asSequence().associate { (k, v) -> k to treeNodeToJsonElement(v) },
        )

        is ArrayNode -> JsonArray(
            node.elements().asSequence().map { treeNodeToJsonElement(it) }.toList(),
        )

        is NumericNode -> JsonPrimitive(node.numberValue())

        is ValueNode -> when {
            node.isNull -> JsonNull
            node.isTextual -> JsonPrimitive(node.asText())
            node.isBoolean -> JsonPrimitive(node.asBoolean())
            else -> JsonPrimitive(node.asText())
        }

        else -> JsonNull
    }
}

/**
 * Jackson-based implementation of [ScenarioParser].
 *
 * Uses Jackson with YAML support for parsing scenario files.
 * The polymorphic [ScenarioStep] types are handled via [JsonTypeInfo.As.WRAPPER_OBJECT].
 *
 * TODO: Replace with kotlinx.serialization implementation when official YAML support is added.
 *       Track: https://github.com/Kotlin/kotlinx.serialization/issues/1836
 */
class JacksonScenarioParser : ScenarioParser {

    private val jsonElementModule = SimpleModule().apply {
        addDeserializer(JsonElement::class.java, JsonElementDeserializer())
    }

    @Suppress("DEPRECATION")
    private val objectMapper: ObjectMapper = ObjectMapper(
        YAMLFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION),
    ).apply {
        registerKotlinModule()
        registerModule(jsonElementModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
        configure(DeserializationFeature.READ_ENUMS_USING_TO_STRING, true)
        configure(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS, true)
        configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)
        enable(com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
    }

    override fun parseScenarioDefinition(yaml: String): ScenarioDefinition = try {
        // YAML file structure matches Scenario, so we parse Scenario and wrap it
        val root = requireNotNull(objectMapper.readTree(yaml)) { "Scenario YAML must be an object" }
        require(root.isObject) { "Scenario YAML must be an object" }
        requireWellFormedSnapshotExpectations(root)
        val client = root.path("client")
        val profile = client.path("profile")
        require(profile.isMissingNode || profile.isNull || !client.has("replies")) {
            "client.profile sets the client replies, so client.replies cannot be declared with it, not even empty"
        }
        requireWellFormedClientReplies(client.path("replies"), "client.replies")
        // Jackson otherwise coerces numbers, strings and null into this document mutation flag.
        root.path("steps").forEach { step ->
            val applyEdits = step.path("formatting").path("applyEdits")
            require(applyEdits.isMissingNode || applyEdits.isBoolean) {
                "formatting.applyEdits must be a boolean"
            }
        }
        val scenario = objectMapper.readValue(yaml, Scenario::class.java)
        scenario.xfail?.let { xfail ->
            require(xfail.issue > 0) { "xfail.issue must be a gvy issue number" }
            require(xfail.reason.isNotBlank()) { "xfail.reason must say what is wrong" }
            xfail.match?.let { Regex(it) }.let {} // an invalid regex is a parse error, not a runtime surprise
        }
        ScenarioDefinition(scenario = scenario)
    } catch (e: JsonProcessingException) {
        throw ScenarioParseException("Failed to parse scenario YAML", e)
    } catch (e: IllegalArgumentException) {
        throw ScenarioParseException("Failed to parse scenario YAML", e)
    }

    /** Parses a client profile file (see [ClientProfileDefinition]) with the same strict rules as a scenario. */
    fun parseClientProfile(yaml: String): ClientProfileDefinition = try {
        val root = requireNotNull(objectMapper.readTree(yaml)) { "A client profile must be an object" }
        require(root.isObject) { "A client profile must be an object" }
        requireWellFormedClientReplies(root.path("replies"), "profile replies")
        objectMapper.readValue(yaml, ClientProfileDefinition::class.java)
    } catch (e: JsonProcessingException) {
        throw ScenarioParseException("Failed to parse client profile YAML", e)
    } catch (e: IllegalArgumentException) {
        throw ScenarioParseException("Failed to parse client profile YAML", e)
    }
}

/**
 * Validates snapshot syntax only in step checks. Protocol payloads and expected JSON values are opaque data,
 * even when they contain keys named `expect` or `snapshot`. Jackson rejects misspelled typed fields separately.
 */
internal fun requireWellFormedSnapshotExpectations(node: JsonNode) {
    node.path("steps")
        .flatMap { step -> step.flatMap { body -> body.path("checks").toList() } }
        .map { check -> check.path("expect") }
        .filter { expectation -> expectation.has("snapshot") }
        .forEach { expectation ->
            val keys = expectation.properties().map { it.key }
            require(keys == listOf("snapshot")) {
                "A snapshot expectation takes the single key 'snapshot'; found keys $keys"
            }
            val path = expectation.path("snapshot")
            require(path.isTextual && path.textValue().isNotBlank()) {
                "A snapshot expectation needs a nonblank string 'snapshot' path"
            }
        }
}

/**
 * Rejects client replies whose error code is not a JSON integer: Jackson would otherwise coerce `1.5` or `"7"`.
 * Reply bodies stay opaque data otherwise; shape and method names are checked by [ClientConfig] and [ClientReply].
 * [label] names the map in messages, e.g. `client.replies`.
 */
internal fun requireWellFormedClientReplies(replies: JsonNode, label: String) {
    replies.properties().forEach { (method, reply) ->
        val error = reply.path("error")
        if (!error.isMissingNode && !error.isNull) {
            require(error.isObject) { "$label '$method' error must be an object with code and message" }
            val code = error.path("code")
            require(code.isIntegralNumber && code.canConvertToInt()) {
                "$label '$method' error.code must be an integer; found $code"
            }
            require(error.path("message").isTextual) {
                "$label '$method' error.message must be a string"
            }
        }
    }
}

// =============================================================================
// Data Classes
// =============================================================================
// These are pure Kotlin data classes with Jackson annotations for polymorphism.
// TODO: When migrating to kotlinx.serialization:
//       - Add @Serializable annotations
//       - Remove Jackson annotations
//       - Use sealed class polymorphism with @SerialName
// =============================================================================

data class ScenarioDefinition(val scenario: Scenario, val source: String = "")

data class Scenario(
    val name: String,
    val description: String? = null,
    val server: ServerConfig = ServerConfig(),
    val workspace: WorkspaceConfig? = null,
    /** How the harness client answers requests the server sends to it; omitted keeps the harness defaults. */
    val client: ClientConfig? = null,
    val xfail: Xfail? = null,
    val steps: List<ScenarioStep>,
) {
    init {
        client?.profile?.let { profile ->
            val declaring = steps.withIndex()
                .filter { (_, step) -> step is ScenarioStep.Initialize && step.capabilities != null }
                .map { (index, _) -> index + 1 }
            require(declaring.isEmpty()) {
                "client.profile '$profile' sets the initialize capabilities, so initialize steps $declaring cannot " +
                    "declare capabilities; drop the profile and spell out both capabilities and client.replies instead"
            }
        }
    }
}

/** Scenario-level behaviour of the harness client, which stands in for an editor or an agent. */
data class ClientConfig(
    /**
     * Replies keyed by server-to-client request method. Methods not listed keep the harness default, and a listed
     * method gets the same reply for every request.
     */
    val replies: Map<String, ClientReply> = emptyMap(),
    /**
     * A recorded real client: its file under `client-profiles/` supplies the `initialize` capabilities and the
     * replies. A profile is complete, so it cannot be combined with [replies] or declared initialize capabilities.
     */
    val profile: ClientProfile? = null,
) {
    init {
        val unknown = replies.keys - SCRIPTABLE_SERVER_REQUESTS
        require(unknown.isEmpty()) {
            "client.replies cannot script $unknown; scriptable methods: ${SCRIPTABLE_SERVER_REQUESTS.sorted()}"
        }
        require(profile == null || replies.isEmpty()) {
            "client.profile '$profile' sets the client replies, so client.replies cannot be declared with it; " +
                "drop the profile and spell out both capabilities and client.replies instead"
        }
    }
}

/** One scripted reply: exactly one of a success [result] (any JSON, including null) or a JSON-RPC [error]. */
data class ClientReply(val result: JsonElement? = null, val error: ClientError? = null) {
    init {
        require((result == null) != (error == null)) { "A client reply needs exactly one of 'result' or 'error'" }
    }
}

/** A JSON-RPC error response; [data] is optional and sent as given. */
data class ClientError(val code: Int, val message: String, val data: JsonElement? = null)

/**
 * Marks a scenario as a known product bug: it must fail until the bug is fixed, then the marker must go.
 *
 * [issue] is the gvy issue number, [reason] says what is wrong, and [match] (optional regex searched in the failure
 * message) keeps a different failure from being accepted as the known one.
 */
data class Xfail(val issue: Int, val reason: String, val match: String? = null)

data class ServerConfig(
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val mode: ServerLaunchMode = ServerLaunchMode.Stdio,
    val trustFromClient: Boolean = false,
)

enum class ServerLaunchMode {
    Stdio,
    Socket,
    InProcess,
}

/**
 * The scenario's temporary workspace: a copy of [fixture] (if any), then [files] written over it.
 * [files] maps workspace-relative paths to file text; cursor markers in that text are stripped and registered.
 */
data class WorkspaceConfig(val fixture: String? = null, val files: Map<String, String> = emptyMap())

/** Which directory a `writeFile` or `deleteFile` path is relative to. */
enum class DiskRoot {
    /** The scenario's workspace (`{{workspace.path}}`). */
    WORKSPACE,

    /** A sibling directory next to the workspace that the harness creates and removes (`{{outside.path}}`). */
    OUTSIDE,
}

/**
 * Represents a single step in a test scenario.
 *
 * Jackson polymorphism uses WRAPPER_OBJECT style to match YAML structure:
 * ```yaml
 * - initialize: { rootUri: "..." }
 * - request: { method: "..." }
 * ```
 *
 * TODO: When migrating to kotlinx.serialization, use sealed interface with @SerialName:
 *       @Serializable sealed interface ScenarioStep {
 *           @Serializable @SerialName("initialize") data class Initialize(...) : ScenarioStep
 *       }
 */
@JsonTypeInfo(use = Id.NAME, include = As.WRAPPER_OBJECT)
@JsonSubTypes(
    Type(value = ScenarioStep.Initialize::class, name = "initialize"),
    Type(value = ScenarioStep.Initialized::class, name = "initialized"),
    Type(value = ScenarioStep.Shutdown::class, name = "shutdown"),
    Type(value = ScenarioStep.Exit::class, name = "exit"),
    Type(value = ScenarioStep.CloseStdin::class, name = "closeStdin"),
    Type(value = ScenarioStep.AwaitExit::class, name = "awaitExit"),
    Type(value = ScenarioStep.OpenDocument::class, name = "openDocument"),
    Type(value = ScenarioStep.ChangeDocument::class, name = "changeDocument"),
    Type(value = ScenarioStep.SaveDocument::class, name = "saveDocument"),
    Type(value = ScenarioStep.CloseDocument::class, name = "closeDocument"),
    Type(value = ScenarioStep.SendRequest::class, name = "request"),
    Type(value = ScenarioStep.SendNotification::class, name = "notification"),
    Type(value = ScenarioStep.WaitNotification::class, name = "waitNotification"),
    Type(value = ScenarioStep.Assert::class, name = "assert"),
    Type(value = ScenarioStep.Completion::class, name = "completion"),
    Type(value = ScenarioStep.CodeAction::class, name = "codeAction"),
    Type(value = ScenarioStep.Formatting::class, name = "formatting"),
    Type(value = ScenarioStep.Rename::class, name = "rename"),
    Type(value = ScenarioStep.Wait::class, name = "wait"),
    Type(value = ScenarioStep.WriteFile::class, name = "writeFile"),
    Type(value = ScenarioStep.DeleteFile::class, name = "deleteFile"),
    // CLI testing steps
    Type(value = ScenarioStep.DownloadPlugin::class, name = "downloadPlugin"),
    Type(value = ScenarioStep.CliCommand::class, name = "cli"),
    Type(value = ScenarioStep.GoldenAssert::class, name = "goldenAssert"),
)
sealed interface ScenarioStep {
    data class Initialize(
        val rootUri: String? = null,
        val initializationOptions: JsonElement? = null,
        /**
         * Client capabilities sent on `initialize`, as opaque JSON so unknown and deliberately invalid shapes survive.
         * Omitted keeps the harness default, or the `client.profile` capabilities when the scenario names a profile
         * (which forbids declaring them here); an explicit `null` is sent as JSON null.
         */
        val capabilities: JsonElement? = null,
    ) : ScenarioStep

    data object Initialized : ScenarioStep

    data object Shutdown : ScenarioStep

    data object Exit : ScenarioStep

    /**
     * Closes the server process's standard input, as a client that crashed or was killed would, without sending
     * `shutdown` or `exit`. Stdio servers only; closing twice is harmless.
     */
    data object CloseStdin : ScenarioStep

    /**
     * Waits for the server process to exit on its own, without sending anything. Fails with an assertion when it is
     * still alive after [timeoutMs]. A non-null [expectExitCode] is compared with the exit code; [saveAs] stores
     * `{ "exitCode": <n> }`. Stdio servers only.
     */
    data class AwaitExit(
        val timeoutMs: Long = DEFAULT_AWAIT_EXIT_TIMEOUT_MS,
        val expectExitCode: Int? = null,
        val saveAs: String? = null,
    ) : ScenarioStep {
        companion object {
            const val DEFAULT_AWAIT_EXIT_TIMEOUT_MS = 5_000L
        }
    }

    data class Wait(val duration: Long) : ScenarioStep

    /**
     * Creates or overwrites a file on disk and tells the server nothing, as a shell command or formatter would.
     * [path] is relative to [root]; cursor markers in [text] are stripped and registered like `workspace.files`.
     */
    data class WriteFile(val path: String, val text: String = "", val root: DiskRoot = DiskRoot.WORKSPACE) :
        ScenarioStep

    /** Deletes a file on disk and tells the server nothing. The file must exist. */
    data class DeleteFile(val path: String, val root: DiskRoot = DiskRoot.WORKSPACE) : ScenarioStep

    data class OpenDocument(
        val uri: String? = null,
        val path: String? = null,
        val languageId: String = "groovy",
        val version: Int = 1,
        /** The buffer text; when omitted, the file's current contents (as an editor opening it would send). */
        val text: String? = null,
    ) : ScenarioStep

    data class ChangeDocument(
        val uri: String? = null,
        val path: String? = null,
        /** Omitted versions advance the last high-level document version; explicit values are sent unchanged. */
        val version: Int? = null,
        val text: String? = null, // Full document replacement (null range in LSP)
        val contentChanges: List<TestTextDocumentContentChangeEvent> = emptyList(),
    ) : ScenarioStep

    data class SaveDocument(val uri: String? = null, val path: String? = null, val text: String? = null) : ScenarioStep

    data class CloseDocument(val uri: String? = null, val path: String? = null) : ScenarioStep

    data class SendRequest(
        val method: String,
        val params: JsonElement? = null,
        val saveAs: String? = null,
        val extract: List<JsonExtraction> = emptyList(),
        val timeoutMs: Long? = null,
    ) : ScenarioStep

    data class SendNotification(val method: String, val params: JsonElement? = null) : ScenarioStep

    data class WaitNotification(
        val method: String,
        val checks: List<JsonCheck> = emptyList(),
        val saveAs: String? = null,
        val optional: Boolean = false,
        val timeoutMs: Long? = null,
    ) : ScenarioStep

    data class Assert(val source: String? = null, val checks: List<JsonCheck> = emptyList()) : ScenarioStep

    // High-level DSL steps (syntactic sugar for common LSP operations)
    data class Completion(
        val uri: String? = null,
        val path: String? = null,
        val line: Int? = null,
        val character: Int? = null,
        /** A position object or a placeholder such as `"{{cursor.name}}"`; excludes [line] and [character]. */
        val position: JsonElement? = null,
        val checks: List<JsonCheck> = emptyList(),
    ) : ScenarioStep

    data class CodeAction(
        val uri: String? = null,
        val path: String? = null,
        val range: TestRange? = null,
        val checks: List<JsonCheck> = emptyList(),
    ) : ScenarioStep

    data class Formatting(
        val uri: String? = null,
        val path: String? = null,
        val tabSize: Int = 4,
        val insertSpaces: Boolean = true,
        val checks: List<JsonCheck> = emptyList(),
        /** Check { edits, text } against the immediately preceding open, then send the resulting buffer. */
        val applyEdits: Boolean = false,
    ) : ScenarioStep

    data class Rename(
        val uri: String? = null,
        val path: String? = null,
        val line: Int? = null,
        val character: Int? = null,
        /** A position object or a placeholder such as `"{{cursor.name}}"`; excludes [line] and [character]. */
        val position: JsonElement? = null,
        val newName: String = "",
        val checks: List<JsonCheck> = emptyList(),
    ) : ScenarioStep

    // =========================================================================
    // CLI Testing Steps
    // =========================================================================

    /**
     * Downloads a Jenkins plugin from the Jenkins releases repository.
     * Plugins are cached in tests/e2e/resources/plugins/ for reproducibility.
     */
    data class DownloadPlugin(
        val id: String,
        val version: String,
        val source: PluginSource = PluginSource.JENKINS_RELEASES,
        val saveAs: String? = null, // Variable name to store downloaded path
    ) : ScenarioStep

    /**
     * Executes a GLS CLI command and captures the result.
     */
    data class CliCommand(
        val command: String, // e.g., "jenkins extract"
        val args: List<String> = emptyList(),
        val saveAs: String? = null, // Variable name to store result
        val checks: List<JsonCheck> = emptyList(), // Assertions on output
        val timeoutSeconds: Long = 60,
        val expectExitCode: Int = 0,
    ) : ScenarioStep

    /**
     * Compares an output file against a golden (expected) file.
     * If updateGolden system property is set, updates the golden file instead.
     */
    data class GoldenAssert(
        val actual: String, // Path to actual output file (supports {{variables}})
        val expected: String, // Path to golden file (relative to resources/golden/)
        val mode: GoldenMode = GoldenMode.JSON,
        val message: String? = null,
    ) : ScenarioStep
}

// =============================================================================
// Supporting Types
// =============================================================================

/**
 * Test-specific representation of LSP TextDocumentContentChangeEvent.
 * Named with 'Test' prefix to avoid confusion with org.eclipse.lsp4j.TextDocumentContentChangeEvent.
 */
data class TestTextDocumentContentChangeEvent(
    val range: TestRange? = null,
    val rangeLength: Int? = null,
    val text: String = "",
)

data class TestRange(val start: TestPosition, val end: TestPosition)

data class TestPosition(val line: Int, val character: Int)

data class JsonExtraction(val variable: String, val jsonPath: String)

data class JsonCheck(
    val jsonPath: String,
    val expect: JsonExpectation,
    val message: String? = null,
    val id: String? = null,
    val xfail: Xfail? = null,
)

data class JsonExpectation(
    val type: ExpectationType = ExpectationType.EXISTS,
    val value: JsonElement? = null,
    val values: List<JsonElement> = emptyList(),
    /**
     * Name of a snapshot file under the snapshot directory; compared instead of [type], so it excludes [value].
     *
     * Inside `waitNotification` a snapshot does not select the notification: while waiting it only requires the
     * JSONPath to exist. Add a content check, or `saveAs` the notification and snapshot it in a later `assert` step.
     */
    val snapshot: String? = null,
) {
    init {
        if (type == ExpectationType.EQUALS || type == ExpectationType.NOT_EQUALS) {
            requireNotNull(value) { "A $type expectation requires 'value'; use 'value: null' for JSON null" }
        }
        require(snapshot == null || (value == null && values.isEmpty())) {
            "A snapshot expectation cannot also set value or values"
        }
    }
}

enum class ExpectationType {
    EXISTS,
    NOT_EXISTS,
    EQUALS,
    NOT_EQUALS,
    CONTAINS,
    NOT_CONTAINS,
    CONTAINS_ANY,
    CONTAINS_ALL,
    MATCHES_REGEX,
    SIZE,
    EMPTY,
    NOT_EMPTY,
    GTE, // Greater than or equal
    LTE, // Less than or equal
    ANY_CONTAINS, // For arrays: any element contains the substring
    NONE_CONTAINS, // For arrays: no element contains the substring
}

// =============================================================================
// CLI Testing Supporting Types
// =============================================================================

enum class PluginSource {
    JENKINS_RELEASES, // https://repo.jenkins-ci.org/releases/
    MAVEN_CENTRAL, // For plugins published to Maven Central
    LOCAL, // Local file path
}

enum class GoldenMode {
    JSON, // Structural JSON comparison (ignores formatting)
    JSON_NORMALIZED, // JSON comparison with path normalization (replaces workspace paths)
    NDJSON, // Newline-delimited JSON comparison (each line is a separate JSON object)
    TEXT, // Exact text comparison
    BINARY, // Binary comparison
}
