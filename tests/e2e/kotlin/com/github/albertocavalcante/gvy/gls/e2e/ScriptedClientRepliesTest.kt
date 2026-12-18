// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.testing.client.HarnessLanguageClient
import com.github.albertocavalcante.gvy.gls.testing.client.ScriptedReply
import com.google.gson.Gson
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.spi.json.JsonSmartJsonProvider
import com.jayway.jsonpath.spi.mapper.JsonSmartMappingProvider
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.eclipse.lsp4j.ApplyWorkspaceEditParams
import org.eclipse.lsp4j.ConfigurationItem
import org.eclipse.lsp4j.ConfigurationParams
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.Unregistration
import org.eclipse.lsp4j.UnregistrationParams
import org.eclipse.lsp4j.WorkDoneProgressCreateParams
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonPrimitive as KotlinxJsonPrimitive

/**
 * Scripted replies to server-to-client requests, observed from the server's side of a real in-process JSON-RPC
 * connection: the server end is an LSP4J proxy and the client end is the harness client behind the same codec.
 */
class ScriptedClientRepliesTest {
    @TempDir
    lateinit var workspaceRoot: Path

    private val server = SessionTestServer()

    @Test
    fun `an error reply reaches the server as a JSON-RPC error with the chosen code message and data`() {
        val data = JsonObject().apply { addProperty("hint", "declined") }
        val replies = mapOf(
            "window/workDoneProgress/create" to ScriptedReply.Error(-32601, "Unhandled method", data),
        )
        start(replies).use { session ->
            val failure = catchThrowable { remote().createProgress(createParams()).await() }

            assertThat(failure).isInstanceOf(ExecutionException::class.java)
            val error = (failure.cause as ResponseErrorException).responseError
            assertThat(error.code).isEqualTo(-32601)
            assertThat(error.message).isEqualTo("Unhandled method")
            assertThat(Gson().toJson(error.data)).isEqualTo("""{"hint":"declined"}""")
            val wire = session.transmittedText()
            assertThat(wire).contains("\"error\":{\"code\":-32601,\"message\":\"Unhandled method\"")
            assertThat(wire).contains("\"data\":{\"hint\":\"declined\"}")
        }
    }

    @Test
    fun `an error reply without data sends no data and later requests are still answered`() {
        val replies = mapOf("workspace/configuration" to ScriptedReply.Error(-32601, "Unhandled method"))
        start(replies).use { session ->
            val failure = catchThrowable {
                remote().configuration(configurationParams(1)).await()
            }
            assertThat((failure.cause as ResponseErrorException).responseError.data).isNull()
            assertThat(session.transmittedText()).doesNotContain("\"data\"")

            // An unlisted method on the same connection still gets today's default answer.
            assertThat(remote().createProgress(createParams()).await()).isNull()
        }
    }

    @Test
    fun `result replies are sent as the scripted JSON`() {
        val folders = JsonParser.parseString("""[{"uri":"file:///a","name":"a"}]""")
        val replies = mapOf(
            "workspace/configuration" to ScriptedReply.Result(JsonParser.parseString("""[{"a":"b"},null]""")),
            "workspace/applyEdit" to ScriptedReply.Result(JsonParser.parseString("""{"applied":true}""")),
            "workspace/workspaceFolders" to ScriptedReply.Result(folders),
            "window/workDoneProgress/create" to ScriptedReply.Result(JsonNull.INSTANCE),
        )
        start(replies).use {
            val configuration = remote().configuration(configurationParams(2)).await()
            assertThat(asJson(configuration)).isEqualTo(JsonParser.parseString("""[{"a":"b"},null]"""))
            assertThat(remote().applyEdit(ApplyWorkspaceEditParams(WorkspaceEdit())).await().isApplied)
                .isTrue()
            assertThat(remote().workspaceFolders().await().map { it.name }).containsExactly("a")
            assertThat(remote().createProgress(createParams()).await()).isNull()
        }
    }

    @Test
    fun `methods that are not scripted answer exactly as without any script`() {
        val unscripted = mapOf("window/showMessageRequest" to ScriptedReply.Error(-32601, "Unhandled method"))

        val default = start(emptyMap()).use { session ->
            exerciseUnscriptedMethods()
            session.transmittedText()
        }
        val scripted = start(unscripted).use { session ->
            exerciseUnscriptedMethods()
            session.transmittedText()
        }

        assertThat(default).contains("\"applied\":false", "Workspace edits are not supported by this client")
        assertThat(scripted).isEqualTo(default)
    }

    @Test
    fun `every server request is recorded with its method and params whether or not it was scripted`() {
        val replies = mapOf("window/workDoneProgress/create" to ScriptedReply.Error(-32601, "Unhandled method"))
        start(replies).use { session ->
            catchThrowable { remote().createProgress(createParams()).await() }
            remote().configuration(configurationParams(1)).await()
            remote().workspaceFolders().await()

            val recorded = session.client.serverRequests
            assertThat(recorded.map { it.method }).containsExactly(
                "window/workDoneProgress/create",
                "workspace/configuration",
                "workspace/workspaceFolders",
            )
            assertThat(recorded[0].params).isEqualTo(createParams())
            assertThat(recorded[2].params).isNull()
        }
    }

    @Test
    fun `scripting a method the client cannot route is rejected`() {
        val client = HarnessLanguageClient()

        assertThatThrownBy { client.scriptReplies(mapOf("window/typo" to ScriptedReply.Error(-32601, "x"))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("window/typo")
    }

    @Test
    fun `the initialize step installs the scenario replies and client requests is an assert source`() {
        val definition = JacksonScenarioParser().parseScenarioDefinition(
            """
            name: scripted-replies
            client:
              replies:
                window/workDoneProgress/create:
                  error: { code: -32601, message: "Unhandled method", data: { uri: "{{workspace.uri}}" } }
                workspace/configuration:
                  result: ["{{workspace.uri}}", null]
                workspace/applyEdit:
                  error: { code: -32602, message: Invalid params, data: null }
            steps: []
            """.trimIndent(),
        )
        start(emptyMap()).use { session ->
            val context = ScenarioContext(
                definition = definition,
                session = session,
                workspace = ScenarioWorkspace(workspaceRoot),
                jsonPathConfig = Configuration.builder()
                    .jsonProvider(JsonSmartJsonProvider()).mappingProvider(JsonSmartMappingProvider()).build(),
            ).also { it.registerBuiltInVariables() }
            InitializeStepExecutor().execute(ScenarioStep.Initialize(), context)

            val failure = catchThrowable { remote().createProgress(createParams()).await() }
            val error = (failure.cause as ResponseErrorException).responseError
            assertThat(error.code).isEqualTo(-32601)
            val interpolated = JsonParser.parseString(Gson().toJson(error.data)).asJsonObject.get("uri")
            assertThat(interpolated).isEqualTo(JsonPrimitive(context.workspace.rootUri))
            val rejected = catchThrowable { remote().applyEdit(ApplyWorkspaceEditParams(WorkspaceEdit())).await() }
            assertThat((rejected.cause as ResponseErrorException).responseError.data).isNull()
            val configured = remote().configuration(configurationParams(2)).await()
            assertThat(asJson(configured)).isEqualTo(asJson(listOf(context.workspace.rootUri, null)))

            AssertStepExecutor().execute(
                ScenarioStep.Assert(
                    source = "client.requests",
                    checks = listOf(
                        check("$[*].method", ExpectationType.CONTAINS, "window/workDoneProgress/create"),
                        check("$[*].method", ExpectationType.CONTAINS, "workspace/configuration"),
                        check("$[?(@.method == 'workspace/workspaceFolders')]", ExpectationType.EMPTY),
                    ),
                ),
                context,
            )
            // The bug-check shape of a scenario: a recorded create request makes the EMPTY expectation fail.
            assertThatThrownBy {
                AssertStepExecutor().execute(
                    ScenarioStep.Assert(
                        source = "client.requests",
                        checks = listOf(
                            check(CREATE_FILTER, ExpectationType.EMPTY, message = "none"),
                        ),
                    ),
                    context,
                )
            }.isInstanceOf(AssertionError::class.java)
                .hasMessageContaining("Actual: [{\"method\":\"window/workDoneProgress/create\",\"params\":{\"token\":")
        }
    }

    @Test
    fun `a client profile declines server requests with method not found like Claude Code`() {
        val definition = JacksonScenarioParser().parseScenarioDefinition(
            "name: claude-code-profile\nclient: { profile: claude-code }\nsteps: []\n",
        )
        start(emptyMap()).use { session ->
            val context = ScenarioContext(
                definition = definition,
                session = session,
                workspace = ScenarioWorkspace(workspaceRoot),
                jsonPathConfig = Configuration.builder()
                    .jsonProvider(JsonSmartJsonProvider()).mappingProvider(JsonSmartMappingProvider()).build(),
            ).also { it.registerBuiltInVariables() }
            InitializeStepExecutor().execute(ScenarioStep.Initialize(), context)

            val declined = listOf(
                "window/workDoneProgress/create" to catchThrowable { remote().createProgress(createParams()).await() },
                "workspace/configuration" to catchThrowable { remote().configuration(configurationParams(1)).await() },
                "workspace/workspaceFolders" to catchThrowable { remote().workspaceFolders().await() },
            )
            declined.forEach { (method, failure) ->
                val error = (failure.cause as ResponseErrorException).responseError
                assertThat(error.code).isEqualTo(-32601)
                assertThat(error.message).isEqualTo("Unhandled method $method")
            }
            assertThat(session.client.serverRequests.map { it.method })
                .containsExactlyElementsOf(declined.map { it.first })
        }
    }

    @Test
    fun `a scenario without client replies leaves the harness defaults in place`() {
        val definition = ScenarioDefinition(Scenario(name = "no-client", steps = emptyList()))
        start(emptyMap()).use { session ->
            val context = ScenarioContext(
                definition = definition,
                session = session,
                workspace = ScenarioWorkspace(workspaceRoot),
                jsonPathConfig = Configuration.builder()
                    .jsonProvider(JsonSmartJsonProvider()).mappingProvider(JsonSmartMappingProvider()).build(),
            ).also { it.registerBuiltInVariables() }
            InitializeStepExecutor().execute(ScenarioStep.Initialize(), context)

            assertThat(remote().createProgress(createParams()).await()).isNull()
        }
    }

    private fun exerciseUnscriptedMethods() {
        val remote = remote()
        remote.createProgress(createParams()).await()
        remote.registerCapability(RegistrationParams(listOf(Registration("1", WATCHED_FILES))))
            .await()
        remote.unregisterCapability(UnregistrationParams(listOf(Unregistration("1", WATCHED_FILES))))
            .await()
        remote.applyEdit(ApplyWorkspaceEditParams(WorkspaceEdit())).await()
        remote.workspaceFolders().await()
        remote.configuration(configurationParams(2))
            .await()
    }

    private fun start(replies: Map<String, ScriptedReply>): LanguageServerSession {
        val session = LanguageServerSessionFactory(createServer = { server })
            .start(ServerConfig(mode = ServerLaunchMode.InProcess), "scripted-client-replies")
        session.client.scriptReplies(replies)
        return session
    }

    private fun <T> CompletableFuture<T>.await(): T = get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

    /** The server decodes untyped result items as Gson trees; compare them as JSON. */
    private fun asJson(items: List<Any?>) = JsonParser.parseString(Gson().toJson(items))

    private fun remote(): LanguageClient = requireNotNull(server.connectedClient)

    private fun configurationParams(items: Int) = ConfigurationParams(List(items) { ConfigurationItem() })

    private fun createParams() = WorkDoneProgressCreateParams(Either.forLeft<String, Int>("token-1"))

    private fun check(path: String, type: ExpectationType, value: String? = null, message: String? = null) = JsonCheck(
        jsonPath = path,
        expect = JsonExpectation(type = type, value = value?.let { KotlinxJsonPrimitive(it) }),
        message = message,
    )

    private fun LanguageServerSession.transmittedText(): String =
        Base64.getDecoder().decode(requireNotNull(snapshotWireEvidence()).transmitted.prefixBase64)
            .toString(Charsets.UTF_8)

    private companion object {
        const val TIMEOUT_SECONDS = 5L
        const val CREATE_FILTER = "$[?(@.method == 'window/workDoneProgress/create')]"
        const val WATCHED_FILES = "workspace/didChangeWatchedFiles"
    }
}
