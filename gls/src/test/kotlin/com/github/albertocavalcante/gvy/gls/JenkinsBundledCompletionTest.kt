// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JenkinsBundledCompletionTest {

    private var serverHandle: TestLanguageServerHandle? = null

    @BeforeEach
    fun setup() {
        val runner = TestLanguageServerRunner()
        serverHandle = runner.startInMemoryServer()

        // Initialize the server with a workspace folder so Jenkins file detection works
        val initParams = InitializeParams().apply {
            capabilities = ClientCapabilities()
            workspaceFolders = listOf(WorkspaceFolder("file:///tmp/jenkins-test", "jenkins-test"))
            initializationOptions = mapOf("groovy.languageServer.engine" to "native")
        }
        serverHandle!!.server.initialize(initParams).get()
        serverHandle!!.server.initialized(InitializedParams())

        // Wait for server to be ready and quiescent (background tasks finished)
        serverHandle!!.client.awaitQuiescentStatus()
    }

    @AfterEach
    fun cleanup() {
        serverHandle?.stop()
    }

    @Test
    fun `jenkinsfile should include bundled jenkins step completions`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = """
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

        openDocument(uri, content)

        // Position inside the empty steps block
        val items = requestCompletionsAt(uri, Position(5, 8))

        val sh = items.find { it.label == "sh" }
        assertNotNull(sh, "Bundled Jenkins steps should surface 'sh' completion")
        assertEquals(CompletionItemKind.Function, sh.kind)
        assertTrue(sh.detail?.contains("workflow-durable-task-step") == true)
    }

    @Test
    fun `jenkinsfile should suggest map keys for bundled steps`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = """
            node {
              sh(
                
              )
            }
        """.trimIndent()

        openDocument(uri, content)

        // Position inside the sh map literal area
        val items = requestCompletionsAt(uri, Position(2, 4))

        val returnStdout = items.find { it.label == "returnStdout:" }
        assertNotNull(returnStdout, "Should suggest returnStdout map key for sh")
        assertEquals(CompletionItemKind.Property, returnStdout.kind)
        assertEquals(InsertTextFormat.PlainText, returnStdout.insertTextFormat)
        assertEquals("returnStdout: true", returnStdout.insertText)
    }

    @Test
    fun `jenkinsfile should suggest map keys for declarative options`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = """
            pipeline {
              agent any
              options {
                disableConcurrentBuilds(
                  
                )
              }
            }
        """.trimIndent()

        openDocument(uri, content)

        // Position inside the disableConcurrentBuilds map literal area
        val items = requestCompletionsAt(uri, Position(4, 6))

        val abortPrevious = items.find { it.label == "abortPrevious:" }
        assertNotNull(abortPrevious, "Should suggest abortPrevious map key for disableConcurrentBuilds")
        assertEquals(CompletionItemKind.Property, abortPrevious.kind)
        assertEquals("boolean", abortPrevious.detail)
        // This client omits snippet support, so it receives a complete boolean literal.
        assertEquals(InsertTextFormat.PlainText, abortPrevious.insertTextFormat)
        assertEquals("abortPrevious: true", abortPrevious.insertText)
    }

    @Test
    fun `options block should not suggest groovy keywords or steps`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = """
            pipeline {
              agent any
              options {
                
              }
            }
        """.trimIndent()

        openDocument(uri, content)

        val items = requestCompletionsAt(uri, Position(3, 4))
        val labels = items.map { it.label }

        assertTrue(labels.contains("disableConcurrentBuilds"), "Should suggest declarative options")
        assertTrue(labels.contains("timestamps"), "Should suggest declarative options")
        assertTrue(labels.none { it == "abstract" }, "Should not suggest Groovy keywords in options block")
        assertTrue(labels.none { it == "class" }, "Should not suggest Groovy keywords in options block")
        assertTrue(labels.none { it == "sh" }, "Should not suggest pipeline steps in options block")
    }

    @Test
    fun `unfinished scripted interpolation offers Jenkins globals at the actual open document`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = "node {\n    echo \"Build #${'$'}{current\n}"
        openDocument(uri, content)

        val labels = requestCompletionsAt(uri, Position(1, 27)).map { it.label }

        assertTrue("currentBuild" in labels, "Expected currentBuild for an unfinished interpolation: $labels")
    }

    @Test
    fun `unfinished declarative interpolation offers env even past end of line`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = """
            pipeline {
                agent any
                stages {
                    stage('Build') {
                        steps {
                            echo "Building: ${'$'}{env
                        }
                    }
                }
            }
        """.trimIndent()
        openDocument(uri, content)

        val labels = requestCompletionsAt(uri, Position(5, 40)).map { it.label }

        assertTrue("env" in labels, "Expected env for an unfinished interpolation: $labels")
    }

    @Test
    fun `unfinished interpolation after a member dot does not offer bare globals`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = "node {\n    echo \"Build #${'$'}{env.\n}"
        openDocument(uri, content)

        val labels = requestCompletionsAt(uri, Position(1, content.lines()[1].length)).map { it.label }

        assertFalse("currentBuild" in labels)
        assertFalse("env" in labels)
    }

    @Test
    fun `escaped interpolation in GString text does not offer globals`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = "node {\n    echo \"${'$'}{env} \\${'$'}{cur\""
        openDocument(uri, content)

        val labels = requestCompletionsAt(uri, Position(1, content.lines()[1].lastIndex)).map { it.label }

        assertFalse("currentBuild" in labels)
    }

    @Test
    fun `a repair on the previous line preserves interpolation offsets`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = "node {\n    def value =\n    echo \"${'$'}{cur"
        openDocument(uri, content)

        val labels = requestCompletionsAt(uri, Position(2, content.lines()[2].length)).map { it.label }

        assertTrue("currentBuild" in labels)
    }

    @Test
    fun `interpolation spelling in a comment does not offer globals`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = "node {\n    // echo \"Build #${'$'}{current\n"
        openDocument(uri, content)

        val labels = requestCompletionsAt(uri, Position(1, content.lines()[1].length)).map { it.label }

        assertFalse("currentBuild" in labels)
        assertFalse("env" in labels)
    }

    @Test
    fun `ordinary broken code does not receive interpolation globals`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = "node {\n    echo (\n}"
        openDocument(uri, content)

        val labels = requestCompletionsAt(uri, Position(1, content.lines()[1].length)).map { it.label }

        assertFalse("currentBuild" in labels)
        assertFalse("env" in labels)
    }

    @Test
    fun `jenkinsfile should provide rich hover for Jenkins steps`(): Unit = runBlocking {
        val uri = "file:///tmp/jenkins-test/Jenkinsfile"
        val content = """
            stage('Build') {
                echo 'Building...'
                sh 'make build'
            }
        """.trimIndent()

        openDocument(uri, content)

        // Hover on 'stage' step - line 0, character 0
        val stageHover = requestHoverAt(uri, Position(0, 2))
        assertNotNull(stageHover, "Should have hover for 'stage' step")

        val stageContent = stageHover.contents.right.value
        assertTrue(
            stageContent.contains("Jenkins Step"),
            "Stage hover should show 'Jenkins Step' header. Got: $stageContent",
        )
        assertTrue(
            stageContent.contains("stage"),
            "Stage hover should contain step name. Got: $stageContent",
        )

        // Hover on 'echo' step - line 1
        val echoHover = requestHoverAt(uri, Position(1, 6))
        assertNotNull(echoHover, "Should have hover for 'echo' step")

        val echoContent = echoHover.contents.right.value
        assertTrue(
            echoContent.contains("Jenkins Step") && echoContent.contains("echo"),
            "Echo hover should show Jenkins step documentation. Got: $echoContent",
        )

        // Hover on 'sh' step - line 2
        val shHover = requestHoverAt(uri, Position(2, 6))
        assertNotNull(shHover, "Should have hover for 'sh' step")

        val shContent = shHover.contents.right.value
        assertTrue(
            shContent.contains("Jenkins Step") && shContent.contains("sh"),
            "Sh hover should show Jenkins step documentation. Got: $shContent",
        )
        assertTrue(
            shContent.contains("script"),
            "Sh hover should include script parameter. Got: $shContent",
        )
    }

    private suspend fun openDocument(uri: String, content: String) {
        val textDoc = TextDocumentItem().apply {
            this.uri = uri
            languageId = "groovy"
            version = 1
            text = content
        }

        serverHandle!!.server.textDocumentService.didOpen(
            DidOpenTextDocumentParams().apply {
                textDocument = textDoc
            },
        )
    }

    private suspend fun requestCompletionsAt(uri: String, position: Position): List<CompletionItem> {
        val params = CompletionParams().apply {
            textDocument = TextDocumentIdentifier(uri)
            this.position = position
        }

        val result = serverHandle!!.server.textDocumentService.completion(params).get()
        return result.left
    }

    private suspend fun requestHoverAt(uri: String, position: Position): Hover? {
        val params = HoverParams().apply {
            textDocument = TextDocumentIdentifier(uri)
            this.position = position
        }

        return serverHandle!!.server.textDocumentService.hover(params).get()
    }
}
