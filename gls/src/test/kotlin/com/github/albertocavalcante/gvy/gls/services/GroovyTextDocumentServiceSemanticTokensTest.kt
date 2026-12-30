// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.project.JenkinsProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import com.github.albertocavalcante.gvy.gls.providers.semantictokens.JenkinsSemanticTokenProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GroovyTextDocumentServiceSemanticTokensTest {

    private lateinit var service: GroovyTextDocumentService
    private lateinit var coroutineScope: CoroutineScope
    private lateinit var tempWorkspace: java.nio.file.Path
    private lateinit var strategyRegistry: ProjectStrategyRegistry

    @BeforeEach
    fun setup(): Unit = runBlocking {
        coroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        // One DocumentProvider shared by both services, as GroovyLanguageServer wires them.
        val documentProvider = DocumentProvider()
        val compilationService = GroovyCompilationService(documentProvider = documentProvider)

        tempWorkspace = Files.createTempDirectory("groovy-lsp-test")
        compilationService.workspaceManager.initializeWorkspace(tempWorkspace)

        // Set up strategy registry with Jenkins support
        val jenkinsStrategy = JenkinsProjectStrategy(coroutineScope)
        strategyRegistry = ProjectStrategyRegistry()
        strategyRegistry.register(jenkinsStrategy)
        compilationService.workspaceManager.setStrategyRegistry(strategyRegistry)

        // Initialize Jenkins strategy with file patterns
        val config = ServerConfiguration(
            jenkinsConfig = com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration(
                filePatterns = listOf("**/Jenkinsfile", "**/Jenkinsfile.*"),
            ),
        )
        // Select strategies to populate activeStrategies (required for findCapability)
        strategyRegistry.selectStrategies(tempWorkspace, config)
        jenkinsStrategy.initialize(tempWorkspace, config)
        jenkinsStrategy.awaitInitialization()

        service = GroovyTextDocumentService(
            coroutineScope = coroutineScope,
            compilationService = compilationService,
            options = GroovyTextDocumentServiceOptions(
                client = { null },
                documentProvider = documentProvider,
            ),
        )
    }

    @AfterEach
    fun teardown() {
        strategyRegistry.shutdown()
        coroutineScope.cancel()
        tempWorkspace.toFile().deleteRecursively()
    }

    @Test
    fun `should return semantic tokens for Jenkins pipeline`(): Unit = runBlocking {
        val jenkinsfile = """
            pipeline {
                agent any
                stages {
                    stage('Build') {
                        steps {
                            sh 'make build'
                        }
                    }
                }
            }
        """.trimIndent()

        val uri = "file://$tempWorkspace/Jenkinsfile"

        // Open document
        service.didOpen(
            DidOpenTextDocumentParams().apply {
                textDocument = TextDocumentItem().apply {
                    this.uri = uri
                    languageId = "groovy"
                    version = 1
                    text = jenkinsfile
                }
            },
        )

        // Wait for compilation to complete
        service.awaitDiagnostics(java.net.URI.create(uri))

        // Request semantic tokens
        val result = service.semanticTokensFull(
            SemanticTokensParams(TextDocumentIdentifier(uri)),
        ).get()

        // Should have tokens
        assertTrue(result.data.isNotEmpty(), "Should return tokens for Jenkinsfile")

        // Data should be in groups of 5 integers
        assertEquals(0, result.data.size % 5, "Token data should be groups of 5 integers")

        // Should contain pipeline, agent, stages, stage, steps tokens
        val tokenCount = result.data.size / 5
        assertTrue(tokenCount >= 5, "Should have at least 5 tokens (pipeline, agent, stages, stage, steps)")
    }

    @Test
    fun `Jenkins parameter authoring fixture has nonoverlapping semantic tokens`(): Unit = runBlocking {
        val resource = requireNotNull(
            javaClass.classLoader.getResource("fixtures/jenkins-declarative/parameters-blank.Jenkinsfile"),
        )
        val source = resource.readText().replace("/*caret*/", "")
        val uri = tempWorkspace.resolve("Jenkinsfile").toUri()
        Files.writeString(tempWorkspace.resolve("Jenkinsfile"), source)
        service.didOpen(
            DidOpenTextDocumentParams(TextDocumentItem(uri.toString(), "jenkinsfile", 1, source)),
        )
        service.awaitDiagnostics(uri)

        val encoded = service.semanticTokensFull(SemanticTokensParams(TextDocumentIdentifier(uri.toString()))).get()
        val tokens = decode(encoded.data)
        val overlaps = tokens.zipWithNext().filter { (first, second) ->
            first.line == second.line && first.start + first.length > second.start
        }

        assertTrue(tokens.isNotEmpty())
        assertTrue(overlaps.isEmpty(), "Overlapping protocol ranges: $overlaps")
        val pipelineLine = source.lines().indexOfFirst { it.startsWith("pipeline") }
        val pipeline = tokens.filter { it.line == pipelineLine && it.start == 0 }
        assertEquals(
            listOf(DecodedToken(pipelineLine, 0, "pipeline".length, JenkinsSemanticTokenProvider.TokenTypes.MACRO)),
            pipeline,
        )
    }

    private data class DecodedToken(
        val line: Int,
        val start: Int,
        val length: Int,
        val type: Int,
    )

    private fun decode(data: List<Int>): List<DecodedToken> {
        var line = 0
        var start = 0
        assertEquals(0, data.size % 5)
        return data.chunked(5).map { encoded ->
            val (deltaLine, deltaStart, length) = encoded
            val type = encoded[3]
            line += deltaLine
            start = if (deltaLine == 0) start + deltaStart else deltaStart
            DecodedToken(line, start, length, type)
        }
    }

    @Test
    fun `should return Groovy semantic tokens for non-Jenkins file`(): Unit = runBlocking {
        val groovyFile = """
            class Example {
                def method() {
                    println "hello"
                }
            }
        """.trimIndent()

        val uri = "file://$tempWorkspace/Example.groovy"

        service.didOpen(
            DidOpenTextDocumentParams().apply {
                textDocument = TextDocumentItem().apply {
                    this.uri = uri
                    languageId = "groovy"
                    version = 1
                    text = groovyFile
                }
            },
        )

        val result = service.semanticTokensFull(
            SemanticTokensParams(TextDocumentIdentifier(uri)),
        ).get()

        // Should have Groovy semantic tokens (class, method, etc.) but no Jenkins-specific tokens
        assertTrue(result.data.isNotEmpty(), "Regular Groovy files should have Groovy semantic tokens")

        // Data should be in groups of 5 integers
        assertEquals(0, result.data.size % 5, "Token data should be groups of 5 integers")

        // Should have at least tokens for class name and method name
        val tokenCount = result.data.size / 5
        assertTrue(tokenCount >= 2, "Should have at least 2 tokens (class and method)")
    }

    @Test
    fun `should handle Jenkins file with wrapper blocks`(): Unit = runBlocking {
        val jenkinsfile = """
            pipeline {
                agent any
                stages {
                    stage('Deploy') {
                        steps {
                            timeout(time: 10, unit: 'MINUTES') {
                                withCredentials([usernamePassword(credentialsId: 'creds')]) {
                                    sh 'deploy.sh'
                                }
                            }
                        }
                    }
                }
            }
        """.trimIndent()

        val uri = "file://$tempWorkspace/Jenkinsfile"

        service.didOpen(
            DidOpenTextDocumentParams().apply {
                textDocument = TextDocumentItem().apply {
                    this.uri = uri
                    languageId = "groovy"
                    version = 1
                    text = jenkinsfile
                }
            },
        )

        // Wait for compilation to complete
        service.awaitDiagnostics(java.net.URI.create(uri))

        val result = service.semanticTokensFull(
            SemanticTokensParams(TextDocumentIdentifier(uri)),
        ).get()

        // Should have tokens
        assertTrue(result.data.isNotEmpty(), "Should return tokens for Jenkinsfile with wrappers")

        // Should contain timeout, withCredentials, usernamePassword tokens
        val tokenCount = result.data.size / 5
        assertTrue(tokenCount >= 8, "Should have tokens for pipeline structure and wrappers")
    }
}
