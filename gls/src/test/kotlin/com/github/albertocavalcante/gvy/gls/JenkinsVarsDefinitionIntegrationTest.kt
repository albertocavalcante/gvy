// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentService
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Integration tests for Jenkins Shared Library vars/ directory go-to-definition support.
 *
 * Verifies that Ctrl+Click on a method call like `buildPlugin()` navigates to `vars/buildPlugin.groovy`.
 */
class JenkinsVarsDefinitionIntegrationTest {

    companion object {
        private const val FIXTURE_PATH = "fixtures/jenkins-shared-library"
    }

    private var serverHandle: TestLanguageServerHandle? = null
    private lateinit var workspaceRoot: Path

    @BeforeEach
    fun setup() {
        workspaceRoot = copyFixtureToTempDir()
        Files.writeString(
            workspaceRoot.resolve("vars/notify.groovy"),
            "def call(Object msg) {\n    echo msg.toString()\n}\n",
        )

        val runner = TestLanguageServerRunner()
        serverHandle = runner.startInMemoryServer()

        val initParams = InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder(workspaceRoot.toUri().toString(), "test"))
        }
        serverHandle!!.server.initialize(initParams).get()
        serverHandle!!.server.initialized(InitializedParams())

        // Wait for workspace initialization to complete.
        // The initialized() call triggers startAsyncDependencyResolution() which runs
        // initializeWorkspaces() synchronously to set up project strategies (including
        // Jenkins strategy). The server sends groovy/status notifications with quiescent=true
        // when all background initialization (including strategy setup) is complete.
        serverHandle!!.client.awaitQuiescentStatus()
    }

    @AfterEach
    fun cleanup() {
        serverHandle?.stop()
        workspaceRoot.toFile().deleteRecursively()
    }

    /**
     * Copy fixture resources to a temp directory for test isolation.
     */
    private fun copyFixtureToTempDir(): Path {
        val tempDir = Files.createTempDirectory("jenkins-shared-lib-test")

        val fixtureUrl = javaClass.classLoader.getResource(FIXTURE_PATH)
            ?: error("Fixture not found: $FIXTURE_PATH")

        val fixturePath = Path.of(fixtureUrl.toURI())
        fixturePath.toFile().copyRecursively(tempDir.toFile())

        return tempDir
    }

    @Test
    fun `should navigate to vars file from method call`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "node {\n    buildPlugin()\n}"

        openDocument(uri, content)
        // Position at 'buildPlugin' method name (line 1, char 4-14)
        val definitions = requestDefinitionAt(uri, Position(1, 6))

        assertNotNull(definitions, "Should find definitions for buildPlugin()")
        assertEquals(1, definitions.size, "Should have exactly one definition")
        assertTrue(
            definitions[0].uri.endsWith("vars/buildPlugin.groovy"),
            "Definition should point to vars/buildPlugin.groovy, but was: ${definitions[0].uri}",
        )
    }

    @Test
    fun `should navigate to vars file from the first characters of the step name`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "node {\n    deployApp(name: 'x')\n}"

        openDocument(uri, content)

        // Every column of `deployApp` (line 1, chars 4..12) plus the position just after its last character.
        for (character in 4..13) {
            val definitions = requestDefinitionAt(uri, Position(1, character))
            assertEquals(1, definitions.size, "one definition expected at character $character")
            assertTrue(
                definitions[0].uri.endsWith("vars/deployApp.groovy"),
                "character $character resolved to ${definitions[0].uri}",
            )
        }
    }

    @Test
    fun `should navigate to different vars files`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "node {\n    deployApp()\n}"

        openDocument(uri, content)
        val definitions = requestDefinitionAt(uri, Position(1, 6))

        assertNotNull(definitions, "Should find definitions for deployApp()")
        assertEquals(1, definitions.size, "Should have exactly one definition")
        assertTrue(
            definitions[0].uri.endsWith("vars/deployApp.groovy"),
            "Definition should point to vars/deployApp.groovy, but was: ${definitions[0].uri}",
        )
    }

    @Test
    fun `should not find definition for unknown method`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "node {\n    unknownMethod()\n}"

        openDocument(uri, content)
        val definitions = requestDefinitionAt(uri, Position(1, 6))

        // unknownMethod doesn't exist in vars/, so no definition should be found
        assertTrue(
            definitions.isEmpty(),
            "Should not find definition for unknownMethod()",
        )
    }

    @Test
    fun `local variable named like a vars step resolves to its declaration`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "def deployApp = 'local'\nprintln deployApp"

        openDocument(uri, content)
        // Position at 'deployApp' in "println deployApp" (line 1, char 8-16)
        val definitions = requestDefinitionAt(uri, Position(1, 10))

        assertEquals(1, definitions.size, "Should have exactly one definition, but was: $definitions")
        assertEquals(uri, definitions[0].uri, "Local variable must resolve within the Jenkinsfile")
        assertEquals(0, definitions[0].range.start.line, "Local variable must resolve to its declaration line")
    }

    @Test
    fun `script method named like a vars step resolves to the script method`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "def deployApp() {\n    echo 'local'\n}\nnode {\n    deployApp()\n}"

        openDocument(uri, content)
        // Position at 'deployApp' in "    deployApp()" (line 4, char 4-12)
        val definitions = requestDefinitionAt(uri, Position(4, 6))

        assertEquals(1, definitions.size, "Should have exactly one definition, but was: $definitions")
        assertEquals(uri, definitions[0].uri, "Script method call must resolve within the Jenkinsfile")
        assertEquals(0, definitions[0].range.start.line, "Script method call must resolve to the local method")
    }

    @Test
    fun `helper method in a methods-only vars file resolves to the local method`(): Unit = runBlocking {
        // A vars file with only method declarations has no top-level statements, so Groovy gives its
        // script class no source position and the AST tracker never records it as a parent.
        // The test server sends no jenkins.filePatterns, so the default vars/*.groovy pattern enables Jenkins mode.
        val varsFile = workspaceRoot.resolve("vars/buildPlugin.groovy")
        val content = "def call() {\n    deployApp()\n    buildPlugin()\n}\n\ndef deployApp() {\n    echo 'local'\n}"
        Files.writeString(varsFile, content)
        val uri = varsFile.toUri().toString()

        openDocument(uri, content)

        // Guard: an unshadowed global in the same file still resolves to vars/, so Jenkins mode is active.
        // Position at 'buildPlugin' in "    buildPlugin()" (line 2, char 4-14)
        val globalDefinitions = requestDefinitionAt(uri, Position(2, 6))
        assertEquals(1, globalDefinitions.size, "buildPlugin() should resolve, but was: $globalDefinitions")
        assertTrue(
            globalDefinitions[0].uri.endsWith("vars/buildPlugin.groovy"),
            "buildPlugin() should resolve to vars/buildPlugin.groovy, but was: ${globalDefinitions[0].uri}",
        )

        // Position at 'deployApp' in "    deployApp()" (line 1, char 4-12)
        val definitions = requestDefinitionAt(uri, Position(1, 6))

        assertEquals(1, definitions.size, "Should have exactly one definition, but was: $definitions")
        assertEquals(uri, definitions[0].uri, "Helper call must resolve within the vars file")
        assertEquals(5, definitions[0].range.start.line, "Helper call must resolve to the local helper method")
    }

    @Test
    fun `call on a typed receiver whose class declares the method does not resolve to vars file`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "class Helper {\n    def deployApp() { 'helper' }\n}\n" +
            "Helper helper = new Helper()\nhelper.deployApp()"

        openDocument(uri, content)
        // Position at 'deployApp' in "helper.deployApp()" (line 4, char 7-15)
        val definitions = requestDefinitionAt(uri, Position(4, 10))

        assertTrue(
            definitions.none { it.uri.endsWith("vars/deployApp.groovy") },
            "typed helper.deployApp() must not resolve to vars/, but was: ${definitions.map { it.uri }}",
        )
    }

    @Test
    fun `call on a def local initialized with a map literal does not resolve to vars file`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "def helper = [:]\nhelper.deployApp()"

        openDocument(uri, content)
        // Position at 'deployApp' in "helper.deployApp()" (line 1, char 7-15)
        val definitions = requestDefinitionAt(uri, Position(1, 10))

        assertTrue(
            definitions.none { it.uri.endsWith("vars/deployApp.groovy") },
            "a map receiver dispatches to the map, not vars/, but was: ${definitions.map { it.uri }}",
        )
    }

    @Test
    fun `call on a def local initialized with a constructor resolves to the class method`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "class Helper {\n    def deployApp() { 'helper' }\n}\n" +
            "def helper = new Helper()\nhelper.deployApp()"

        openDocument(uri, content)
        // Position at 'deployApp' in "helper.deployApp()" (line 4, char 7-15)
        val definitions = requestDefinitionAt(uri, Position(4, 10))

        assertEquals(1, definitions.size, "helper.deployApp() should resolve, but was: $definitions")
        assertEquals(uri, definitions[0].uri, "helper.deployApp() must resolve within the Jenkinsfile")
        assertEquals(1, definitions[0].range.start.line, "helper.deployApp() must resolve to Helper.deployApp")
    }

    @Test
    fun `call on a dynamically typed steps field in a src class resolves to vars file`(): Unit = runBlocking {
        // Shared-library classes reach globals through a script or steps reference: CpsScript.invokeMethod
        // dispatches the call to the vars/ global even though src/ files are not Jenkins-mode files.
        val srcFile = workspaceRoot.resolve("src/org/example/Deployer.groovy")
        val content = "package org.example\n\nclass Deployer {\n    def steps\n\n" +
            "    void run() {\n        steps.deployApp()\n    }\n}"
        Files.writeString(srcFile, content)
        val uri = srcFile.toUri().toString()

        openDocument(uri, content)
        // Position at 'deployApp' in "        steps.deployApp()" (line 6, char 14-22)
        val definitions = requestDefinitionAt(uri, Position(6, 16))

        assertEquals(1, definitions.size, "steps.deployApp() should resolve, but was: $definitions")
        assertTrue(
            definitions[0].uri.endsWith("vars/deployApp.groovy"),
            "steps.deployApp() should resolve to vars/deployApp.groovy, but was: ${definitions[0].uri}",
        )
    }

    @Test
    fun `implicit call inside a class declared in a Jenkinsfile does not resolve to vars file`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "class H {\n    def go() {\n        deployApp()\n    }\n}\nnode {\n    new H().go()\n}"

        openDocument(uri, content)
        // Position at 'deployApp' in "        deployApp()" (line 2, char 8-16)
        val definitions = requestDefinitionAt(uri, Position(2, 10))

        assertTrue(
            definitions.none { it.uri.endsWith("vars/deployApp.groovy") },
            "deployApp() inside class H must not resolve to vars/, but was: ${definitions.map { it.uri }}",
        )
    }

    @Test
    fun `implicit call inside a static script method does not resolve to vars file`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        val content = "static def f() {\n    deployApp()\n}\nnode {\n    f()\n}"

        openDocument(uri, content)
        // Position at 'deployApp' in "    deployApp()" (line 1, char 4-12)
        val definitions = requestDefinitionAt(uri, Position(1, 6))

        assertTrue(
            definitions.none { it.uri.endsWith("vars/deployApp.groovy") },
            "deployApp() in a static method has no script instance, but was: ${definitions.map { it.uri }}",
        )
    }

    @Test
    fun `call in a non-Jenkins source file does not resolve to vars file`(): Unit = runBlocking {
        val srcFile = workspaceRoot.resolve("src/org/example/Deployer.groovy")
        val content = "package org.example\n\nclass Deployer {\n    void run() {\n        deployApp()\n    }\n}"
        Files.writeString(srcFile, content)
        val uri = srcFile.toUri().toString()

        openDocument(uri, content)
        // Position at 'deployApp' in "        deployApp()" (line 4, char 8-16)
        val definitions = requestDefinitionAt(uri, Position(4, 10))

        assertTrue(
            definitions.none { it.uri.endsWith("vars/deployApp.groovy") },
            "deployApp() in a src/ class must not resolve to vars/, but was: ${definitions.map { it.uri }}",
        )
    }

    /**
     * FIXME: src/ class resolution is partially implemented - infrastructure is in place (src/ in source roots,
     * class name matching for simple/fully-qualified names) but the cursor-to-AST-node resolution doesn't find
     * the ConstructorCallExpression at the expected position. Needs more investigation.
     */
    @org.junit.jupiter.api.Disabled("FIXME: src/ class resolution - cursor position/AST node type needs investigation")
    @Test
    fun `should navigate to class definition in src directory`(): Unit = runBlocking {
        // The buildPlugin.groovy fixture already imports org.example.BuildHelper from src/
        val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
        // Import the class and use it
        val content = """
            import org.example.BuildHelper
            
            node {
                def helper = new BuildHelper()
                helper.runBuild()
            }
        """.trimIndent()

        openDocument(uri, content)
        // Open the src file too so it gets compiled
        val srcUri = workspaceRoot.resolve("src/org/example/BuildHelper.groovy").toUri().toString()
        openDocument(srcUri, Files.readString(workspaceRoot.resolve("src/org/example/BuildHelper.groovy")))

        // Position at 'BuildHelper' in "new BuildHelper()" on line 3 (0-indexed)
        // "    def helper = new BuildHelper()"
        // Position 21 should hit "BuildHelper" after "new "
        val definitions = requestDefinitionAt(uri, Position(3, 21))

        assertNotNull(definitions, "Should find definitions for BuildHelper")
        assertTrue(
            definitions.isNotEmpty(),
            "Should have at least one definition for BuildHelper (definitions: ${definitions.size})",
        )
        assertTrue(
            definitions.any { it.uri.contains("src/org/example/BuildHelper.groovy") },
            "Definition should point to src/org/example/BuildHelper.groovy, but was: ${definitions.map { it.uri }}",
        )
    }

    @Test
    fun `vars step named notify resolves for non-zero and named args but not for zero-arg Object notify`(): Unit =
        runBlocking {
            val uri = workspaceRoot.resolve("Jenkinsfile").toUri().toString()
            val content = "node {\n    notify('a')\n    notify channel: 'c'\n    notify()\n}"

            openDocument(uri, content)

            val oneArgDefs = requestDefinitionAt(uri, Position(1, 6))
            assertEquals(1, oneArgDefs.size, "Expected one definition for notify('a'), got: $oneArgDefs")
            assertTrue(
                oneArgDefs[0].uri.endsWith("vars/notify.groovy"),
                "notify('a') should jump to vars/notify.groovy, got: ${oneArgDefs[0].uri}",
            )

            val namedArgDefs = requestDefinitionAt(uri, Position(2, 6))
            assertEquals(1, namedArgDefs.size, "Expected one definition for notify channel: 'c', got: $namedArgDefs")
            assertTrue(
                namedArgDefs[0].uri.endsWith("vars/notify.groovy"),
                "notify channel: 'c' should jump to vars/notify.groovy, got: ${namedArgDefs[0].uri}",
            )

            val zeroArgDefs = requestDefinitionAt(uri, Position(3, 6))
            assertTrue(
                zeroArgDefs.none { it.uri.endsWith("vars/notify.groovy") },
                "notify() must not jump to vars/notify.groovy, got: ${zeroArgDefs.map { it.uri }}",
            )
        }

    private suspend fun openDocument(uri: String, content: String) {
        serverHandle!!.server.textDocumentService.didOpen(
            DidOpenTextDocumentParams().apply {
                textDocument = TextDocumentItem().apply {
                    this.uri = uri
                    languageId = "groovy"
                    version = 1
                    text = content
                }
            },
        )
        // Wait for diagnostics (and thus compilation) to be ready before proceeding.
        // This is necessary because definition() relies on the compilation ensured by awaitDiagnostics().
        (serverHandle!!.server.textDocumentService as GroovyTextDocumentService)
            .awaitDiagnostics(java.net.URI.create(uri))
    }

    private suspend fun requestDefinitionAt(uri: String, pos: Position): List<Location> {
        val params = DefinitionParams().apply {
            textDocument = TextDocumentIdentifier(uri)
            position = pos
        }
        val result = serverHandle!!.server.textDocumentService.definition(params).get()
        return if (result.isLeft) {
            result.left
        } else {
            result.right.map { Location(it.targetUri, it.targetRange) }
        }
    }
}
