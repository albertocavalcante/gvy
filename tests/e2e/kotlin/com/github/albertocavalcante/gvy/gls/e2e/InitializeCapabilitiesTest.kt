// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.testing.client.HarnessLanguageClient
import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.spi.json.JsonSmartJsonProvider
import com.jayway.jsonpath.spi.mapper.JsonSmartMappingProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.jsonrpc.Endpoint
import org.eclipse.lsp4j.jsonrpc.MessageConsumer
import org.eclipse.lsp4j.jsonrpc.RemoteEndpoint
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import org.eclipse.lsp4j.jsonrpc.services.ServiceEndpoints
import org.eclipse.lsp4j.services.LanguageServer
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.ExecutionException

private const val DEFAULT_CAPABILITIES =
    """{"textDocument":{"documentSymbol":{"hierarchicalDocumentSymbolSupport":true}}}"""

class InitializeCapabilitiesTest {
    @TempDir
    lateinit var workspaceRoot: Path

    @Test
    fun `omitting capabilities preserves default folders and a typed initialization result`() {
        val wire = InitializeWireCapture(workspaceRoot)

        InitializeStepExecutor().execute(initialize(), wire.context)

        val params = wire.params.single()
        assertThat(params["processId"]).isEqualTo(JsonPrimitive(ProcessHandle.current().pid().toInt()))
        assertThat(params["workspaceFolders"]).isEqualTo(
            Json.parseToJsonElement(
                """[{"uri":"${wire.context.workspace.rootUri}","name":"${workspaceRoot.fileName}"}]""",
            ),
        )
        assertThat(params["capabilities"]).isEqualTo(Json.parseToJsonElement(DEFAULT_CAPABILITIES))
        assertThat(wire.context.state.initializedResult?.capabilities?.documentSymbolProvider?.left).isTrue()
        assertThat(wire.context.lastResult).isEqualTo(JsonBridge.toJsonElement(wire.context.state.initializedResult))
    }

    @Test
    fun `omitting capabilities sends exactly the bytes the harness always sent`() {
        val wire = InitializeWireCapture(workspaceRoot)

        InitializeStepExecutor().execute(initialize(), wire.context)

        val uri = Json.encodeToString(JsonPrimitive(wire.context.workspace.rootUri))
        val name = Json.encodeToString(JsonPrimitive(workspaceRoot.fileName.toString()))
        val pid = ProcessHandle.current().pid().toInt()
        assertThat(wire.serializedParams.single()).isEqualTo(
            """{"processId":$pid,"rootUri":null,"capabilities":$DEFAULT_CAPABILITIES,""" +
                """"workspaceFolders":[{"uri":$uri,"name":$name}]}""",
        )
    }

    @Test
    fun `declared capabilities replace only the capabilities member`() {
        val declared = InitializeWireCapture(workspaceRoot)
        val default = InitializeWireCapture(workspaceRoot)

        val capabilities = """{"general":{"positionEncodings":["utf-8"]}}"""
        InitializeStepExecutor().execute(initialize(capabilities), declared.context)
        InitializeStepExecutor().execute(initialize(), default.context)

        assertThat(declared.serializedParams.single()).isEqualTo(
            default.serializedParams.single().replace(DEFAULT_CAPABILITIES, capabilities),
        )
    }

    @TestFactory
    fun `symbol hierarchy encoding and folder advertisements reach initialize unchanged`(): List<DynamicTest> =
        listOf(false, true).map { hierarchical ->
            dynamicTest("hierarchicalDocumentSymbolSupport=$hierarchical") {
                val wire = InitializeWireCapture(workspaceRoot)
                val doc = """"textDocument":{"documentSymbol":{"hierarchicalDocumentSymbolSupport":$hierarchical}}"""
                val capabilities = "{$doc," +
                    """"general":{"positionEncodings":["utf-8","utf-16"]},""" +
                    """"workspace":{"workspaceFolders":$hierarchical}}"""

                InitializeStepExecutor().execute(initialize(capabilities), wire.context)

                assertThat(wire.params.single()["capabilities"])
                    .isEqualTo(Json.parseToJsonElement(capabilities))
                assertThat(wire.context.state.initializedResult).isInstanceOf(InitializeResult::class.java)
            }
        }

    @Test
    fun `opaque capability data and initialization options interpolate without schema interpretation`() {
        val wire = InitializeWireCapture(workspaceRoot)
        val capabilities = """{"experimental":{"expect":{"snapshot":"opaque"},"uri":"{{workspace.uri}}"}}"""
        val options = """{"expect":{"snapshot":"settings-data"},"uri":"{{workspace.uri}}"}"""

        InitializeStepExecutor().execute(initialize(capabilities, options), wire.context)

        val rootUri = wire.context.workspace.rootUri
        val expectedCapabilities = Json.parseToJsonElement(capabilities.replace("{{workspace.uri}}", rootUri))
        val expectedOptions = Json.parseToJsonElement(options.replace("{{workspace.uri}}", rootUri))
        assertThat(wire.params.single()["capabilities"]).isEqualTo(expectedCapabilities)
        assertThat(wire.params.single()["initializationOptions"]).isEqualTo(expectedOptions)
        assertThat(wire.context.variables["client.initializationOptions"]).isEqualTo(expectedOptions)
    }

    @TestFactory
    fun `explicit invalid capability payloads reach the peer and remote failures surface`(): List<DynamicTest> =
        listOf("null", "false", "[]", "\"invalid\"").map { payload ->
            dynamicTest(payload) {
                val wire = InitializeWireCapture(workspaceRoot, reject = true)

                assertThatThrownBy { InitializeStepExecutor().execute(initialize(payload), wire.context) }
                    .isInstanceOf(ExecutionException::class.java)
                    .hasCauseInstanceOf(ResponseErrorException::class.java)
                    .hasStackTraceContaining("invalid capabilities")

                assertThat(wire.params.single()).containsKey("capabilities")
                assertThat(wire.params.single()["capabilities"]).isEqualTo(Json.parseToJsonElement(payload))
                assertThat(wire.context.state.initializedResult).isNull()
            }
        }

    @Test
    fun `the raw request route retains arbitrary initialize negative controls`() {
        val wire = InitializeWireCapture(workspaceRoot, reject = true)
        val params = Json.parseToJsonElement("""{"capabilities":false,"unexpected":{"snapshot":"raw-data"}}""")

        assertThatThrownBy {
            SendRequestStepExecutor().execute(ScenarioStep.SendRequest("initialize", params), wire.context)
        }.isInstanceOf(ExecutionException::class.java)
            .hasCauseInstanceOf(ResponseErrorException::class.java)

        assertThat(wire.params.single()).isEqualTo(params)
    }

    @Test
    fun `a client profile supplies the capabilities and changes nothing else in initialize`() {
        val profiled = InitializeWireCapture(
            workspaceRoot,
            Scenario(name = "profile", client = ClientConfig(profile = ClientProfile.CLAUDE_CODE), steps = emptyList()),
        )
        val default = InitializeWireCapture(workspaceRoot)

        InitializeStepExecutor().execute(initialize(), profiled.context)
        InitializeStepExecutor().execute(initialize(), default.context)

        val capabilities = ClientProfiles.definition(ClientProfile.CLAUDE_CODE).capabilities
        assertThat(profiled.params.single()["capabilities"]).isEqualTo(capabilities)
        assertThat(profiled.params.single() - "capabilities").isEqualTo(default.params.single() - "capabilities")
    }

    private fun initialize(capabilities: String? = null, options: String? = null): ScenarioStep.Initialize {
        val fields = listOfNotNull(
            capabilities?.let { "capabilities: $it" },
            options?.let { "initializationOptions: $it" },
        )
        val definition = JacksonScenarioParser().parseScenarioDefinition(
            "name: initialize-profile\nsteps: [{ initialize: { ${fields.joinToString(", ")} } }]\n",
        )
        return definition.scenario.steps.single() as ScenarioStep.Initialize
    }
}

/** Real standard-method endpoint and LSP4J codec; the scripted peer records the serialized request before replying. */
private class InitializeWireCapture(
    root: Path,
    scenario: Scenario = Scenario(name = "initialize-capture", steps = emptyList()),
    reject: Boolean = false,
) {
    val params = mutableListOf<JsonObject>()

    /** The `params` member exactly as it was written to the wire. */
    val serializedParams = mutableListOf<String>()
    private val codec = MessageJsonHandler(ServiceEndpoints.getSupportedMethods(LanguageServer::class.java)) {
        it.registerRawJsonRpcParams()
    }
    private val remote: RemoteEndpoint
    val context: ScenarioContext

    init {
        remote = RemoteEndpoint(
            MessageConsumer { message ->
                check(message is RequestMessage && message.method == "initialize")
                val serialized = codec.serialize(message)
                params += Json.parseToJsonElement(serialized).jsonObject.getValue("params").jsonObject
                serializedParams += serialized.substringAfter("\"params\":").removeSuffix("}")
                val response = ResponseMessage().apply {
                    rawId = message.rawId
                    if (reject) {
                        error = ResponseError(ResponseErrorCode.InvalidParams, "invalid capabilities", null)
                    } else {
                        result = InitializeResult(
                            ServerCapabilities().apply { documentSymbolProvider = Either.forLeft(true) },
                        )
                    }
                }
                remote.consume(codec.parseMessage(codec.serialize(response)))
            },
            mockk<Endpoint>(),
        )
        remote.jsonHandler = codec
        codec.methodProvider = remote
        val server = ServiceEndpoints.toServiceObject(remote, LanguageServer::class.java)
        val session = mockk<LanguageServerSession>()
        every { session.server } returns server
        every { session.endpoint } returns remote
        every { session.process } returns null
        every { session.client } returns HarnessLanguageClient()
        context = ScenarioContext(
            definition = ScenarioDefinition(scenario),
            session = session,
            workspace = ScenarioWorkspace(root),
            jsonPathConfig = Configuration.builder()
                .jsonProvider(JsonSmartJsonProvider()).mappingProvider(JsonSmartMappingProvider()).build(),
        ).also { it.registerBuiltInVariables() }
    }
}
