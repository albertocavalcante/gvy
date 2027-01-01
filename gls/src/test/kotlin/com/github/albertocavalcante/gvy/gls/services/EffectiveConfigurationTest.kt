// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.GroovyLanguageServer
import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EffectiveConfigurationTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    fun `JSON RPC initialization applies options at the public endpoint`(): Unit = runBlocking {
        val server = GroovyLanguageServer()
        val executor = Executors.newSingleThreadExecutor()
        val request = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
              "capabilities":{},"initializationOptions":{
                "groovy.diagnostics.providers.disabled":["parser","codenarc","custom-rules","unused-imports"]
              }
            }}
        """.trimIndent()
        val frame = "Content-Length: ${request.toByteArray(Charsets.UTF_8).size}\r\n\r\n$request"
        try {
            ByteArrayInputStream(frame.toByteArray(Charsets.UTF_8)).use { input ->
                ByteArrayOutputStream().use { output ->
                    val launcher = Launcher.Builder<LanguageClient>()
                        .setLocalService(server)
                        .setRemoteInterface(LanguageClient::class.java)
                        .setInput(input)
                        .setOutput(output)
                        .setExecutorService(executor)
                        .create()
                    launcher.startListening().get(10, TimeUnit.SECONDS)
                }
            }
            val endpoint = server.textDocumentService as GroovyTextDocumentService
            assertTrue(endpoint.diagnose(workspace.resolve("Broken.groovy").toUri(), BROKEN).isEmpty())
        } finally {
            server.shutdown().get()
            executor.shutdownNow()
        }
    }

    @Test
    fun `JSON initialization options disable parser diagnostics at the public endpoint`(): Unit = runBlocking {
        val server = GroovyLanguageServer()
        try {
            server.initialize(
                InitializeParams().apply {
                    capabilities = ClientCapabilities()
                    initializationOptions = JsonParser.parseString(
                        """
                        {"groovy.diagnostics.providers.disabled":["parser","codenarc","custom-rules","unused-imports"]}
                        """.trimIndent(),
                    )
                },
            ).get()
            val endpoint = server.textDocumentService as GroovyTextDocumentService
            assertTrue(endpoint.diagnose(workspace.resolve("Broken.groovy").toUri(), BROKEN).isEmpty())
        } finally {
            server.shutdown().get()
        }
    }

    @Test
    fun `initialization options disable parser diagnostics at the public endpoint`(): Unit = runBlocking {
        val server = GroovyLanguageServer()
        try {
            server.initialize(
                InitializeParams().apply {
                    capabilities = ClientCapabilities()
                    initializationOptions = settings(disableParser = true)
                },
            ).get()
            val endpoint = server.textDocumentService as GroovyTextDocumentService

            assertTrue(endpoint.diagnose(workspace.resolve("Broken.groovy").toUri(), BROKEN).isEmpty())
        } finally {
            server.shutdown().get()
        }
    }

    @Test
    fun `live settings disable and reenable parser diagnostics without restart`(): Unit = runBlocking {
        val server = GroovyLanguageServer()
        try {
            server.initialize(
                InitializeParams().apply {
                    capabilities = ClientCapabilities()
                    initializationOptions = settings(disableParser = false)
                },
            ).get()
            val endpoint = server.textDocumentService as GroovyTextDocumentService
            val uri = workspace.resolve("Broken.groovy").toUri()
            assertTrue(endpoint.diagnose(uri, BROKEN).isNotEmpty(), "Control must produce a parser error")

            server.workspaceService.didChangeConfiguration(DidChangeConfigurationParams(settings(true)))
            assertTrue(endpoint.diagnose(uri, BROKEN).isEmpty(), "Disabled providers must stop reporting")

            server.workspaceService.didChangeConfiguration(DidChangeConfigurationParams(settings(false)))
            assertTrue(endpoint.diagnose(uri, BROKEN).isNotEmpty(), "Providers must be enabled again")
        } finally {
            server.shutdown().get()
        }
    }

    @Test
    fun `empty configuration notification preserves initialization options`(): Unit = runBlocking {
        val server = GroovyLanguageServer().apply { connect(mockk<LanguageClient>(relaxed = true)) }
        try {
            server.initialize(
                InitializeParams().apply {
                    capabilities = ClientCapabilities()
                    initializationOptions = settings(disableParser = true)
                },
            ).get()
            val endpoint = server.textDocumentService as GroovyTextDocumentService
            val uri = workspace.resolve("Broken.groovy").toUri()
            assertTrue(endpoint.diagnose(uri, BROKEN).isEmpty(), "Initialization disables diagnostics")
            endpoint.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri.toString(), "groovy", 1, BROKEN)))
            val before = withTimeout(20_000) { endpoint.awaitCurrentDiagnostics(uri, 1) }
            assertTrue(before.complete)

            server.workspaceService.didChangeConfiguration(DidChangeConfigurationParams(emptyMap<String, Any>()))
            val after = withTimeout(20_000) { endpoint.awaitCurrentDiagnostics(uri, 1) }
            assertEquals(before.configurationGeneration, after.configurationGeneration)
            assertTrue(endpoint.diagnose(uri, BROKEN).isEmpty(), "Empty notification must preserve options")

            server.workspaceService.didChangeConfiguration(DidChangeConfigurationParams(settings(disableParser = true)))
            val identical = withTimeout(20_000) { endpoint.awaitCurrentDiagnostics(uri, 1) }
            assertEquals(before.configurationGeneration, identical.configurationGeneration)

            server.workspaceService.didChangeConfiguration(
                DidChangeConfigurationParams(mapOf("groovy.server.maxNumberOfProblems" to 100)),
            )
            val explicitDefault = withTimeout(20_000) { endpoint.awaitCurrentDiagnostics(uri, 1) }
            assertEquals(before.configurationGeneration, explicitDefault.configurationGeneration)

            server.workspaceService.didChangeConfiguration(
                DidChangeConfigurationParams(mapOf("groovy.server.maxNumberOfProblems" to null)),
            )
            val resetDefault = withTimeout(20_000) { endpoint.awaitCurrentDiagnostics(uri, 1) }
            assertEquals(before.configurationGeneration, resetDefault.configurationGeneration)
        } finally {
            server.shutdown().get()
        }
    }

    @Test
    fun `partial configuration notifications merge cumulatively and explicit null resets a key`(): Unit = runBlocking {
        val server = GroovyLanguageServer()
        try {
            server.initialize(
                InitializeParams().apply {
                    capabilities = ClientCapabilities()
                    initializationOptions = settings(disableParser = true) + ("groovy.server.maxNumberOfProblems" to 0)
                },
            ).get()
            val endpoint = server.textDocumentService as GroovyTextDocumentService
            val uri = workspace.resolve("Broken.groovy").toUri()

            server.workspaceService.didChangeConfiguration(
                DidChangeConfigurationParams(settings(disableParser = false)),
            )
            assertTrue(endpoint.diagnose(uri, BROKEN).isEmpty(), "Partial notification must preserve the problem limit")

            server.workspaceService.didChangeConfiguration(
                DidChangeConfigurationParams(mapOf("groovy.server.maxNumberOfProblems" to 100)),
            )
            assertTrue(endpoint.diagnose(uri, BROKEN).isNotEmpty(), "Later change must preserve the enabled parser")

            server.workspaceService.didChangeConfiguration(DidChangeConfigurationParams(settings(disableParser = true)))
            assertTrue(endpoint.diagnose(uri, BROKEN).isEmpty(), "Explicit update must disable the parser")

            server.workspaceService.didChangeConfiguration(
                DidChangeConfigurationParams(mapOf("groovy.server.maxNumberOfProblems" to 99)),
            )
            assertTrue(endpoint.diagnose(uri, BROKEN).isEmpty(), "Later notification must preserve prior live settings")

            server.workspaceService.didChangeConfiguration(
                DidChangeConfigurationParams(
                    JsonParser.parseString("""{"groovy.diagnostics.providers.disabled":null}"""),
                ),
            )
            assertTrue(endpoint.diagnose(uri, BROKEN).isNotEmpty(), "JSON null must reset the specified key")
        } finally {
            server.shutdown().get()
        }
    }

    @Test
    fun `explicit null resets groovy codenarc propertiesFile back to workspace auto-detection`(): Unit = runBlocking {
        Files.writeString(workspace.resolve("codenarc.properties"), "UnnecessarySemicolon.priority=1\n")
        Files.writeString(workspace.resolve("custom.properties"), "UnnecessarySemicolon.enabled=false\n")
        val source = "class Sample {\n    int value = 1;\n}\n"
        val file = Files.writeString(workspace.resolve("Sample.groovy"), source)
        val uri = file.toUri()

        val server = GroovyLanguageServer()
        val ready = CompletableDeferred<Unit>()
        server.connect(quiescentClient(ready))
        try {
            server.initialize(
                InitializeParams().apply {
                    capabilities = ClientCapabilities()
                    workspaceFolders = listOf(WorkspaceFolder(workspace.toUri().toString(), "workspace"))
                    initializationOptions = mapOf(
                        "groovy.diagnostics.providers.disabled" to listOf("parser", "custom-rules", "unused-imports"),
                        "groovy.codenarc.propertiesFile" to "custom.properties",
                    )
                },
            ).get()
            server.initialized(InitializedParams())
            withTimeout(STARTUP_TIMEOUT_MS) { ready.await() }
            val endpoint = server.textDocumentService as GroovyTextDocumentService

            val withExplicit = endpoint.diagnose(uri, source).filter { it.code?.left == "UnnecessarySemicolon" }
            assertTrue(withExplicit.isEmpty(), "Explicit properties file should disable UnnecessarySemicolon")

            server.workspaceService.didChangeConfiguration(
                DidChangeConfigurationParams(
                    JsonParser.parseString("""{"groovy.codenarc.propertiesFile":null}"""),
                ),
            )

            val afterReset = endpoint.diagnose(uri, source).filter { it.code?.left == "UnnecessarySemicolon" }
            assertEquals(
                listOf(DiagnosticSeverity.Error),
                afterReset.map { it.severity },
                "Clearing groovy.codenarc.propertiesFile must restore workspace codenarc.properties auto-detection",
            )
        } finally {
            server.shutdown().get()
        }
    }

    @Test
    fun `explicit null resets jenkins pluginsTxtPath back to workspace auto-detection`(): Unit = runBlocking {
        Files.writeString(workspace.resolve("plugins.txt"), "ansicolor\n")
        Files.writeString(workspace.resolve("custom-plugins.txt"), "junit\n")
        val jenkinsfileContent = """
            pipeline {
              agent any
              stages {
                stage('Build') {
                  steps {
                    
                  }
                }
              }
            }
        """.trimIndent()
        val jenkinsfile = Files.writeString(workspace.resolve("Jenkinsfile"), jenkinsfileContent)
        val uri = jenkinsfile.toUri().toString()

        val server = GroovyLanguageServer()
        val ready = CompletableDeferred<Unit>()
        server.connect(quiescentClient(ready))
        try {
            server.initialize(
                InitializeParams().apply {
                    capabilities = ClientCapabilities()
                    workspaceFolders = listOf(WorkspaceFolder(workspace.toUri().toString(), "workspace"))
                    initializationOptions = mapOf(
                        "jenkins.includeDefaultPlugins" to false,
                        "jenkins.pluginsTxtPath" to "custom-plugins.txt",
                    )
                },
            ).get()
            server.initialized(InitializedParams())
            withTimeout(STARTUP_TIMEOUT_MS) { ready.await() }
            server.textDocumentService.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(uri, "jenkinsfile", 1, jenkinsfileContent)),
            )

            val explicitLabels = completionLabels(server, uri)
            assertTrue("junit" in explicitLabels, "Explicit pluginsTxtPath should provide junit step")
            assertFalse("ansiColor" in explicitLabels, "Explicit pluginsTxtPath should override workspace plugins.txt")

            server.workspaceService.didChangeConfiguration(
                DidChangeConfigurationParams(
                    JsonParser.parseString("""{"jenkins.pluginsTxtPath":null}"""),
                ),
            )

            val autoDetectedLabels = completionLabels(server, uri)
            assertTrue("ansiColor" in autoDetectedLabels, "Clearing jenkins.pluginsTxtPath must restore auto-detection")
            assertFalse("junit" in autoDetectedLabels, "Cleared pluginsTxtPath must no longer use the old custom file")
        } finally {
            server.shutdown().get()
        }
    }

    @Test
    fun `zero problem limit applies to the public diagnose endpoint`(): Unit = runBlocking {
        val server = GroovyLanguageServer()
        try {
            server.initialize(
                InitializeParams().apply {
                    capabilities = ClientCapabilities()
                    initializationOptions = settings(false) + ("groovy.server.maxNumberOfProblems" to 0)
                },
            ).get()
            val endpoint = server.textDocumentService as GroovyTextDocumentService

            assertTrue(endpoint.diagnose(workspace.resolve("Broken.groovy").toUri(), BROKEN).isEmpty())
        } finally {
            server.shutdown().get()
        }
    }

    private fun settings(disableParser: Boolean): Map<String, Any> = mapOf(
        "groovy.diagnostics.providers.disabled" to buildList {
            addAll(listOf("codenarc", "custom-rules", "unused-imports"))
            if (disableParser) add("parser")
        },
    )

    private fun quiescentClient(ready: CompletableDeferred<Unit>): GroovyLanguageClient = mockk(relaxed = true) {
        every { groovyStatus(any()) } answers {
            if (firstArg<StatusNotification>().quiescent) ready.complete(Unit)
        }
    }

    private fun completionLabels(server: GroovyLanguageServer, uri: String): Set<String> {
        val result = server.textDocumentService.completion(
            CompletionParams(TextDocumentIdentifier(uri), Position(JENKINS_STEPS_LINE, JENKINS_STEPS_CHARACTER)),
        ).get(COMPLETION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val items = if (result.isLeft) result.left else result.right.items
        return items.map { it.label }.toSet()
    }

    companion object {
        private const val BROKEN = "class Broken { void method( { }"
        private const val STARTUP_TIMEOUT_MS = 20_000L
        private const val COMPLETION_TIMEOUT_SECONDS = 20L
        private const val JENKINS_STEPS_LINE = 5
        private const val JENKINS_STEPS_CHARACTER = 8
    }
}
