// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Hover for Jenkins step parameters and global variables: they used to fall through to the generic
 * Groovy hover ("String literal", "def env") although the bundled metadata documents them (#1245).
 */
class JenkinsParameterHoverTest {

    private var serverHandle: TestLanguageServerHandle? = null

    @BeforeEach
    fun setup() {
        val runner = TestLanguageServerRunner()
        serverHandle = runner.startInMemoryServer()

        // Initialize the server with a workspace folder so Jenkins file detection works
        val initParams = InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder("file:///tmp/jenkins-test", "jenkins-test"))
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

    private var documents = 0

    @Test
    fun `parameter hover range stays on the key after a supplementary character`(): Unit = runBlocking {
        val line = "    sh(script: '😀', returnStdout: true)"
        val start = line.indexOf("returnStdout")
        val hover = hoverAt("node {\n$line\n}", line = 1, character = start + 2)

        assertTrue(isParameterHover(hover?.contents?.right?.value))
        assertEquals(Range(Position(1, start), Position(1, start + "returnStdout".length)), hover?.range)
    }

    private suspend fun hoverAt(content: String, line: Int, character: Int, name: String = "Jenkinsfile"): Hover? {
        val uri = "file:///tmp/jenkins-test/hover${documents++}/$name"
        openDocument(uri, content)
        return requestHoverAt(uri, Position(line, character))
    }

    private suspend fun hoverText(content: String, line: Int, character: Int, name: String = "Jenkinsfile"): String? =
        hoverAt(content, line, character, name)?.contents?.right?.value

    /** True when [text] is this strategy's parameter hover. */
    private fun isParameterHover(text: String?) = text?.lines()?.firstOrNull()?.contains(" · Parameter") == true

    /** True when [text] is this strategy's global-variable hover. */
    private fun isGlobalHover(text: String?) = text?.startsWith("Jenkins Global\n") == true

    @Test
    fun `hover on a step's named argument shows the parameter documentation`(): Unit = runBlocking {
        val line = "    sh(script: 'make', returnStdout: true)"
        val text = hoverText("node {\n$line\n}", line = 1, character = line.indexOf("returnStdout") + 2)

        assertNotNull(text)
        assertTrue(text.contains("returnStdout") && text.contains("boolean"), "parameter name and type: $text")
        assertTrue(text.contains("return stdout"), "parameter description: $text")
        assertTrue(text.startsWith("sh · Parameter"), "names the step: $text")
    }

    @Test
    fun `hover on a directive entry argument uses the directive's parameter`(): Unit = runBlocking {
        val line = "        string(name: 'X', trim: true)"
        val code = "pipeline {\n    agent any\n    parameters {\n$line\n    }\n}"
        val text = hoverText(code, line = 3, character = line.indexOf("trim") + 1)

        assertNotNull(text)
        assertTrue(text.contains("trim") && text.contains("whitespace"), "string parameter's trim: $text")
    }

    @Test
    fun `hover on a credentials binding argument uses the step's parameter`(): Unit = runBlocking {
        val line = "    withCredentials([string(credentialsId: 'token', variable: 'T')]) {"
        val text = hoverText("node {\n$line\n    }\n}", line = 1, character = line.indexOf("credentialsId") + 2)

        assertNotNull(text)
        assertTrue(text.contains("credentialsId") && text.contains("Secret text"), "credentials binding: $text")
    }

    @Test
    fun `hover on a direct credential binding uses nested metadata`(): Unit = runBlocking {
        val line = "    withCredentials([string(credentialsId: 'token', variable: 'T')]) {}"
        val text = hoverText("node {\n$line\n}", line = 1, character = line.indexOf("string") + 2)
        assertNotNull(text)
        assertTrue(text.contains("Secret text") && text.contains("credentialsId"), "binding method: $text")
    }

    @Test
    fun `top-level credential binding method and argument use nested metadata`(): Unit = runBlocking {
        val line = "withCredentials([string(credentialsId: 'token', variable: 'T')]) {}"
        val method = hoverText(line, line = 0, character = line.indexOf("string") + 2)
        val argument = hoverText(line, line = 0, character = line.indexOf("credentialsId") + 2)

        assertNotNull(method)
        assertTrue(method.contains("Secret text") && method.contains("credentialsId"), "binding method: $method")
        assertNotNull(argument)
        assertTrue(argument.contains("credentialsId") && argument.contains("Secret text"), "binding key: $argument")
    }

    @Test
    fun `local callables prevent credential parameter hover`(): Unit = runBlocking {
        val cases = listOf(
            "def withCredentials(a, b) {}\nwithCredentials([string(credentialsId: 'token')]) {}",
            "def withCredentials = { a, b -> }\nwithCredentials([string(credentialsId: 'token')]) {}",
            "def string = { a -> }\nwithCredentials([string(credentialsId: 'token')]) {}",
        )
        for (code in cases) {
            val prefix = code.substringBefore("credentialsId") + "credentialsId"
            val line = prefix.count { it == '\n' }
            val column = prefix.substringAfterLast('\n').length - 2
            val text = hoverText(code, line, column)
            assertTrue(!isParameterHover(text), "Local callable must not acquire credential metadata: $code: $text")
        }
    }

    @Test
    fun `hover on a Jenkins global variable shows its documentation`(): Unit = runBlocking {
        val line = "    echo env.BRANCH_NAME"
        val text = hoverText("node {\n$line\n}", line = 1, character = line.indexOf("env") + 1)

        assertNotNull(text)
        assertTrue(text.contains("env") && text.contains("Environment variables"), "env documentation: $text")
    }

    @Test
    fun `the parameter hover range is exactly the key`(): Unit = runBlocking {
        val line = "    sh(script: 'make', returnStdout: true)"
        val start = line.indexOf("returnStdout")
        val hover = hoverAt("node {\n$line\n}", line = 1, character = start + 2)

        val range = assertNotNull(hover?.range)
        assertEquals(Range(Position(1, start), Position(1, start + "returnStdout".length)), range)
    }

    @Test
    fun `plain Groovy files get no Jenkins parameter or global hover`(): Unit = runBlocking {
        val line = "sh(script: 'make', returnStdout: true)"
        val param = hoverText(line, line = 0, character = line.indexOf("returnStdout") + 2, name = "Build.groovy")
        val global = hoverText("println env", line = 0, character = 9, name = "Build.groovy")

        assertTrue(!isParameterHover(param), "plain Groovy: $param")
        assertTrue(!isGlobalHover(global), "plain Groovy: $global")
    }

    @Test
    fun `a map literal in a step's closure body is not the step's arguments`(): Unit = runBlocking {
        val line = "        def m = [time: 2]"
        val text = hoverText(
            "node {\n    timeout(time: 1) {\n$line\n    }\n}",
            line = 2,
            character =
            line.indexOf("time") + 1,
        )

        assertTrue(!isParameterHover(text), "closure-body map literal: $text")
    }

    @Test
    fun `a map literal outside any call is not a parameter`(): Unit = runBlocking {
        val line = "    def m = [returnStdout: true]"
        val text = hoverText("node {\n$line\n}", line = 1, character = line.indexOf("returnStdout") + 2)

        assertTrue(!isParameterHover(text), "standalone map literal: $text")
    }

    @Test
    fun `a key of a nested map value is not the outer step's parameter`(): Unit = runBlocking {
        val line = "    sh(label: [script: 'inner'], script: 'make')"
        val text = hoverText("node {\n$line\n}", line = 1, character = line.indexOf("script") + 2)

        assertTrue(!isParameterHover(text), "nested map key picked up sh's script parameter: $text")
    }

    @Test
    fun `a method parameter named env is not the global`(): Unit = runBlocking {
        val line = "    echo env"
        val text = hoverText(
            "def report(env) {\n$line\n}\nnode { report('x') }",
            line = 1,
            character =
            line.indexOf("env") + 1,
        )

        assertTrue(!isGlobalHover(text), "parameter env: $text")
    }

    @Test
    fun `a map that is a call's receiver is not its arguments`(): Unit = runBlocking {
        val line = "    [returnStdout: true].each { echo it.key }"
        val text = hoverText("node {\n$line\n}", line = 1, character = line.indexOf("returnStdout") + 2)

        assertTrue(!isParameterHover(text), "receiver map key: $text")
    }

    @Test
    fun `hover on a declarative option shows the option`(): Unit = runBlocking {
        val line = "        timeout(time: 1, unit: 'HOURS')"
        val code = "pipeline {\n    agent any\n    options {\n$line\n    }\n}"
        val text = hoverText(code, line = 3, character = line.indexOf("timeout") + 2)

        assertNotNull(text)
        assertTrue(text.startsWith("Declarative Option\n") && text.contains("timeout("), "option hover: $text")
    }

    @Test
    fun `a step named like an option keeps the step hover in steps`(): Unit = runBlocking {
        val line = "                timeout(time: 1) { sh 'make' }"
        val code = "pipeline {\n    agent any\n    stages {\n        stage('B') {\n            steps {\n" +
            "$line\n            }\n        }\n    }\n}"
        val text = hoverText(code, line = 5, character = line.indexOf("timeout") + 2)

        assertNotNull(text)
        assertTrue(text.startsWith("Jenkins Step\n") && text.contains("timeout("), "step hover: $text")
    }

    @Test
    fun `hover on declarative sections and directives shows their documentation`(): Unit = runBlocking {
        val lines = listOf("pipeline {", "    agent any", "    options {", "    }", "    stages {", "    }", "}")
        val code = lines.joinToString("\n")
        val agent = hoverText(code, line = 1, character = 6)
        val options = hoverText(code, line = 2, character = 6)
        val stages = hoverText(code, line = 4, character = 6)

        assertTrue(agent?.contains("Specifies where") == true, "agent section: $agent")
        assertTrue(options?.contains("Configure pipeline or stage options") == true, "options directive: $options")
        assertTrue(
            stages?.startsWith("Declarative Section\n") == true && stages.contains("stages { ... }"),
            "stages section: $stages",
        )
    }

    @Test
    fun `a section name used where the section is not allowed keeps the step hover`(): Unit = runBlocking {
        val line = "                stage('inner') { echo 'x' }"
        val code = "pipeline {\n    agent any\n    stages {\n        stage('B') {\n            steps {\n" +
            "$line\n            }\n        }\n    }\n}"
        val text = hoverText(code, line = 5, character = line.indexOf("stage") + 2)

        assertTrue(text == null || !text.contains("Declarative Section"), "stage inside steps: $text")
    }

    @Test
    fun `stages in parallel and matrix blocks keep their section hover`(): Unit = runBlocking {
        val lines = listOf(
            "pipeline {",
            "    agent any",
            "    stages {",
            "        stage('P') {",
            "            parallel {",
            "                stage('a') { steps { echo 'a' } }",
            "            }",
            "        }",
            "        stage('M') {",
            "            matrix {",
            "                agent any",
            "                stages {",
            "                    stage('m') { steps { echo 'm' } }",
            "                }",
            "            }",
            "        }",
            "    }",
            "}",
        )
        val code = lines.joinToString("\n")
        val inParallel = hoverText(code, line = 5, character = lines[5].indexOf("stage") + 2)
        val matrixAgent = hoverText(code, line = 10, character = lines[10].indexOf("agent") + 2)
        val matrixStages = hoverText(code, line = 11, character = lines[11].indexOf("stages") + 2)
        val inMatrix = hoverText(code, line = 12, character = lines[12].indexOf("stage") + 2)

        assertTrue(
            inParallel?.startsWith("Declarative Section\n") == true && inParallel.contains("stage { ... }"),
            "stage in parallel: $inParallel",
        )
        assertTrue(
            matrixAgent?.startsWith("Declarative Section\n") == true && matrixAgent.contains("agent { ... }"),
            "agent in matrix: $matrixAgent",
        )
        assertTrue(
            matrixStages?.startsWith("Declarative Section\n") == true && matrixStages.contains("stages { ... }"),
            "stages in matrix: $matrixStages",
        )
        assertTrue(
            inMatrix?.startsWith("Declarative Section\n") == true && inMatrix.contains("stage { ... }"),
            "stage in matrix stages: $inMatrix",
        )
    }

    @Test
    fun `a direct node agent and each option have declarative hover`(): Unit = runBlocking {
        val code = "pipeline { agent { node { label 'linux'; customWorkspace 'build'; retries 3 } } }"
        val agent = hoverText(code, 0, code.indexOf("node") + 1)
        assertContains(agent, "Declarative Agent")
        assertContains(agent, "node { ... }")

        val types = mapOf("label" to "String", "customWorkspace" to "String", "retries" to "int")
        for ((name, type) in types) {
            val text = hoverText(code, 0, code.indexOf(name) + 1)
            assertContains(text, "Declarative Agent Option")
            assertContains(text, "$name: $type")
        }
    }

    @Test
    fun `scripted node and look-alikes do not have declarative agent hover`(): Unit = runBlocking {
        val scripted = listOf(
            "node { echo 'x' }",
            "pipeline { stages { stage('Build') { steps { script { node { echo 'x' } } } } } }",
        )
        for (code in scripted) {
            val text = hoverText(code, 0, code.indexOf("node") + 1)
            assertContains(text, "Jenkins Step")
            assertContains(text, "node(")
        }

        val lookAlikes = listOf(
            "pipeline { agent { wrap { node { retries 3 } } } }",
            "pipeline { agent { wrap(node { retries 3 }) } }",
            "pipeline { agent { wrapper.node { retries 3 } } }",
            "pipeline { agent { node('linux') { retries 3 } } }",
            "pipeline { agent { if (true) { node { retries 3 } } } }",
        )
        for (code in lookAlikes) {
            val node = hoverText(code, 0, code.indexOf("node") + 1)
            val retry = hoverText(code, 0, code.indexOf("retries") + 1)
            assertTrue(node?.contains("Declarative Agent") != true, "$code: $node")
            assertTrue(retry?.contains("Declarative Agent Option") != true, "$code: $retry")
        }
        val nested = "pipeline { agent { node { wrap { retries 3 } } } }"
        val retry = hoverText(nested, 0, nested.indexOf("retries") + 1)
        assertTrue(retry?.contains("Declarative Agent Option") != true, "$nested: $retry")
    }

    @Test
    fun `a stage inside a scripted parallel map keeps the step hover`(): Unit = runBlocking {
        val line = "                parallel(a: { stage('x') { echo 'x' } })"
        val code = "pipeline {\n    agent any\n    stages {\n        stage('B') {\n            steps {\n" +
            "$line\n            }\n        }\n    }\n}"
        val text = hoverText(code, line = 5, character = line.indexOf("stage") + 2)

        assertTrue(text == null || !text.contains("Declarative Section"), "stage in a parallel map value: $text")
    }

    @Test
    fun `triggers, input, matrix, parallel and axes have declarative hover`(): Unit = runBlocking {
        val lines = listOf(
            "pipeline {",
            "    agent any",
            "    triggers { cron('H 4 * * 1-5') }",
            "    stages {",
            "        stage('I') {",
            "            input { message 'Go?' }",
            "            steps { echo 'i' }",
            "        }",
            "        stage('P') {",
            "            parallel {",
            "                stage('a') { steps { echo 'a' } }",
            "            }",
            "        }",
            "        stage('M') {",
            "            matrix {",
            "                axes { axis { name 'OS'; values 'linux' } }",
            "                stages { stage('m') { steps { echo 'm' } } }",
            "            }",
            "        }",
            "    }",
            "}",
        )
        val code = lines.joinToString("\n")
        fun at(line: Int, word: String) = lines[line].indexOf(word) + 2

        val triggers = hoverText(code, 2, at(2, "triggers"))
        assertContains(triggers, "Declarative Directive")
        assertContains(triggers, "triggers { ... }")
        val input = hoverText(code, 5, at(5, "input"))
        assertContains(input, "Declarative Directive")
        assertContains(input, "input { ... }")
        val parallel = hoverText(code, 9, at(9, "parallel"))
        assertContains(parallel, "Declarative Section")
        assertContains(parallel, "parallel { ... }")
        val matrix = hoverText(code, 14, at(14, "matrix"))
        assertContains(matrix, "Declarative Section")
        assertContains(matrix, "matrix { ... }")
        val axes = hoverText(code, 15, at(15, "axes"))
        assertContains(axes, "Declarative Section")
        assertContains(axes, "axes { ... }")
    }

    @Test
    fun `the input step inside steps keeps the step hover`(): Unit = runBlocking {
        val line = "                input message: 'Go?'"
        val code = "pipeline {\n    agent any\n    stages {\n        stage('B') {\n            steps {\n" +
            "$line\n            }\n        }\n    }\n}"
        val text = hoverText(code, line = 5, character = line.indexOf("input") + 2)

        assertTrue(text == null || !text.contains("Declarative Directive"), "input step: $text")
    }

    @Test
    fun `a dynamic call name gets no Jenkins hover`(): Unit = runBlocking {
        val line = "    \"\${'sh'}\"('make')"
        val text = hoverText("node {\n$line\n}", line = 1, character = line.indexOf("sh") + 1)

        assertTrue(text == null || !text.contains("Jenkins Step"), "dynamic call: $text")
    }

    @Test
    fun `a step inside a plain closure keeps the step hover`(): Unit = runBlocking {
        val line = "                    [1, 2].each { sh 'make' }"
        val code = "pipeline {\n    agent any\n    stages {\n        stage('B') {\n            steps {\n" +
            "                script {\n$line\n                }\n            }\n        }\n    }\n}"
        val text = hoverText(code, line = 6, character = line.indexOf("sh") + 1)

        assertContains(text, "Jenkins Step")
        assertContains(text, "sh(")
    }

    private fun assertContains(text: String?, expected: String) =
        assertTrue(text?.contains(expected) == true, "expected '$expected' in: $text")

    @Test
    fun `a declarative hover range covers the name, not the whole block`(): Unit = runBlocking {
        val code = "pipeline {\n    agent any\n    stages {\n    }\n}"
        val pipeline = assertNotNull(hoverAt(code, line = 0, character = 2))
        val stages = assertNotNull(hoverAt(code, line = 2, character = 6))

        assertTrue(
            pipeline.contents?.right?.value?.startsWith("Declarative Section\n") == true &&
                pipeline.contents?.right?.value?.contains("pipeline { ... }") == true,
        )
        assertEquals(Range(Position(0, 0), Position(0, 8)), pipeline.range)
        assertEquals(Range(Position(2, 4), Position(2, 10)), stages.range)
    }

    /** Guard: passes with or without the strategy (the ordinary hover never mentions the Jenkins env docs). */
    @Test
    fun `a local variable named like a global keeps the ordinary hover`(): Unit = runBlocking {
        val line = "    echo env"
        val text = hoverText("node {\n    def env = 'x'\n$line\n}", line = 2, character = line.indexOf("env") + 1)

        assertTrue(
            text == null || !text.contains("Environment variables available"),
            "local env is not Jenkins env: $text",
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

    private suspend fun requestHoverAt(uri: String, position: Position): Hover? {
        val params = HoverParams().apply {
            textDocument = TextDocumentIdentifier(uri)
            this.position = position
        }

        return serverHandle!!.server.textDocumentService.hover(params).get()
    }
}
