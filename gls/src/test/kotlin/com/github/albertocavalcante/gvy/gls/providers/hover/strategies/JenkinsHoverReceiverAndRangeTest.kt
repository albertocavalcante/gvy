// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.strategies

import com.github.albertocavalcante.gvy.gls.TestLanguageServerHandle
import com.github.albertocavalcante.gvy.gls.TestLanguageServerRunner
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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies Jenkins hover receiver ownership, shadowing protection, and method-name-only hover ranges.
 */
class JenkinsHoverReceiverAndRangeTest {

    @TempDir
    lateinit var workspaceRoot: Path

    private var serverHandle: TestLanguageServerHandle? = null
    private var documents = 0

    @BeforeEach
    fun setup() {
        val varsDir = workspaceRoot.resolve("vars")
        Files.createDirectories(varsDir)
        Files.writeString(varsDir.resolve("deploy.groovy"), "def call(Map args = [:]) { echo 'deploy' }\n")
        Files.writeString(varsDir.resolve("deploy.txt"), "Deploys the service to the target cluster.\n")
        Files.writeString(varsDir.resolve("myPipeline.groovy"), "def call(Closure body) { body() }\n")
        Files.writeString(varsDir.resolve("myPipeline.txt"), "Runs the standard company pipeline.\n")
        Files.writeString(varsDir.resolve("notify.groovy"), "def call(Object msg) { echo msg.toString() }\n")
        Files.writeString(varsDir.resolve("notify.txt"), "Sends a build notification.\n")
        Files.writeString(varsDir.resolve("evaluate.groovy"), "def call(String a, String b) { echo a }\n")
        Files.writeString(varsDir.resolve("evaluate.txt"), "Evaluates two pipeline expressions.\n")
        Files.writeString(varsDir.resolve("print.groovy"), "def call(String a, String b) { echo a }\n")
        Files.writeString(varsDir.resolve("print.txt"), "Prints formatted build output.\n")

        val runner = TestLanguageServerRunner()
        serverHandle = runner.startInMemoryServer()
        val initParams = InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder(workspaceRoot.toUri().toString(), "jenkins-hover-test"))
        }
        serverHandle!!.server.initialize(initParams).get()
        serverHandle!!.server.initialized(InitializedParams())
        serverHandle!!.client.awaitQuiescentStatus()
    }

    @AfterEach
    fun cleanup() {
        serverHandle?.stop()
    }

    @Test
    fun `qualified calls are not hijacked by Jenkins step, vars, or parameter hover`(): Unit = runBlocking {
        val sleepText = hoverText("node {\n    Thread.sleep(1000)\n}", line = 1, character = 12)
        val errorText = hoverText("node {\n    logger.error('failed')\n}", line = 1, character = 12)
        val deployText = hoverText("node {\n    myHelper.deploy()\n}", line = 1, character = 15)
        val clientShLine = "    myClient.sh(returnStdout: true)"
        val clientShText = hoverText("node {\n$clientShLine\n}", line = 1, character = clientShLine.indexOf("sh") + 1)
        val clientParamText = hoverText(
            "node {\n$clientShLine\n}",
            line = 1,
            character = clientShLine.indexOf("returnStdout") + 2,
        )
        val clientTimeoutLine = "        myClient.timeout(time: 5)"
        val clientTimeoutCode = "pipeline {\n    options {\n$clientTimeoutLine\n    }\n}"
        val clientTimeoutText = hoverText(
            clientTimeoutCode,
            line = 2,
            character = clientTimeoutLine.indexOf("timeout") + 2,
        )
        val clientTimeParamText = hoverText(
            clientTimeoutCode,
            line = 2,
            character = clientTimeoutLine.indexOf("time") + 1,
        )

        assertFalse(isJenkinsStepOrVarsHover(sleepText), "Thread.sleep must not show Jenkins step hover: $sleepText")
        assertFalse(isJenkinsStepOrVarsHover(errorText), "logger.error must not show Jenkins step hover: $errorText")
        assertFalse(isJenkinsStepOrVarsHover(deployText), "myHelper.deploy must not show vars hover: $deployText")
        assertFalse(isJenkinsStepOrVarsHover(clientShText), "myClient.sh must not show step hover: $clientShText")
        assertFalse(isParameterHover(clientParamText), "myClient.sh key must not show param hover: $clientParamText")
        assertFalse(
            isJenkinsHover(clientTimeoutText),
            "myClient.timeout must not show Jenkins hover: $clientTimeoutText",
        )
        assertFalse(
            isParameterHover(clientTimeParamText),
            "myClient.timeout key must not show param hover: $clientTimeParamText",
        )
    }

    @Test
    fun `shadowed script methods and non-script class calls are not hijacked`(): Unit = runBlocking {
        val localDeploy = hoverText("def deploy() {}\nnode {\n    deploy()\n}", line = 2, character = 6)
        val localShLine = "    sh(returnStdout: true)"
        val localShCode = "def sh(Map args) {}\nnode {\n$localShLine\n}"
        val localShHover = hoverText(localShCode, line = 2, character = localShLine.indexOf("sh") + 1)
        val localShParamHover = hoverText(localShCode, line = 2, character = localShLine.indexOf("returnStdout") + 2)
        val helperClassCode =
            "class Helper {\n    void run() {\n        sh(returnStdout: true)\n        deploy()\n    }\n}"
        val classShHover = hoverText(helperClassCode, line = 2, character = 9)
        val classParamHover = hoverText(helperClassCode, line = 2, character = 14)
        val classDeployHover = hoverText(helperClassCode, line = 3, character = 10)

        assertFalse(isJenkinsStepOrVarsHover(localDeploy), "Local def deploy() shadowed vars/: $localDeploy")
        assertFalse(isJenkinsStepOrVarsHover(localShHover), "Local def sh() shadowed step: $localShHover")
        assertFalse(isParameterHover(localShParamHover), "Local def sh() shadowed parameter: $localShParamHover")
        assertFalse(isJenkinsStepOrVarsHover(classShHover), "Class method sh() is not a step: $classShHover")
        assertFalse(isParameterHover(classParamHover), "Class method sh() parameter is not a step: $classParamHover")
        assertFalse(isJenkinsStepOrVarsHover(classDeployHover), "Class method deploy() is not vars/: $classDeployHover")
    }

    @Test
    fun `steps and this receivers keep Jenkins step, vars, and parameter hover`(): Unit = runBlocking {
        val stepsShLine = "    steps.sh(script: 'make', returnStdout: true)"
        val stepsShHover = assertNotNull(
            hoverAt("def run(steps) {\n$stepsShLine\n}", line = 1, character = stepsShLine.indexOf("sh") + 1),
        )
        val stepsParamText = hoverText(
            "def run(steps) {\n$stepsShLine\n}",
            line = 1,
            character = stepsShLine.indexOf("returnStdout") + 2,
        )
        val stepsDeployLine = "    steps.deploy()"
        val stepsDeployHover = assertNotNull(
            hoverAt(
                "def run(steps) {\n$stepsDeployLine\n}",
                line = 1,
                character = stepsDeployLine.indexOf("deploy") + 2,
            ),
        )
        val thisShLine = "    this.sh(script: 'make', returnStdout: true)"
        val thisShText = hoverText("node {\n$thisShLine\n}", line = 1, character = thisShLine.indexOf("sh") + 1)
        val thisParamText = hoverText(
            "node {\n$thisShLine\n}",
            line = 1,
            character = thisShLine.indexOf("returnStdout") + 2,
        )
        val classStepsCode =
            "class Helper {\n    def steps\n    void run() {\n        steps.sh(returnStdout: true)\n    }\n}"
        val classStepsShText = hoverText(classStepsCode, line = 3, character = 15)
        val classStepsParamText = hoverText(classStepsCode, line = 3, character = 20)

        assertTrue(isStepHover(stepsShHover.contents?.right?.value, "sh"))
        assertEquals(
            Range(Position(1, stepsShLine.indexOf("sh")), Position(1, stepsShLine.indexOf("sh") + 2)),
            stepsShHover.range,
        )
        assertTrue(isParameterHover(stepsParamText), "steps.sh parameter hover: $stepsParamText")
        assertTrue(isVarsHover(stepsDeployHover.contents?.right?.value, "deploy"))
        assertEquals(
            Range(
                Position(1, stepsDeployLine.indexOf("deploy")),
                Position(1, stepsDeployLine.indexOf("deploy") + "deploy".length),
            ),
            stepsDeployHover.range,
        )
        assertTrue(isStepHover(thisShText, "sh"), "this.sh hover: $thisShText")
        assertTrue(isParameterHover(thisParamText), "this.sh parameter hover: $thisParamText")
        assertTrue(isStepHover(classStepsShText, "sh"), "class steps.sh: $classStepsShText")
        assertTrue(isParameterHover(classStepsParamText), "class steps.sh param: $classStepsParamText")
    }

    @Test
    fun `multi-line scripted step and vars block hover ranges cover only the method name`(): Unit = runBlocking {
        val nodeHover = assertNotNull(
            hoverAt("node {\n    echo 'hi'\n    sh 'make'\n}", line = 0, character = 2),
        )
        val varsHover = assertNotNull(
            hoverAt("myPipeline {\n    echo 'hi'\n    deploy()\n}", line = 0, character = 3),
        )

        assertTrue(isStepHover(nodeHover.contents?.right?.value, "node"))
        assertEquals(Range(Position(0, 0), Position(0, "node".length)), nodeHover.range)

        assertTrue(isVarsHover(varsHover.contents?.right?.value, "myPipeline"))
        assertEquals(Range(Position(0, 0), Position(0, "myPipeline".length)), varsHover.range)
    }

    @Test
    fun `vars steps sharing inherited Object or Script names keep hover unless call fits inherited overload`(): Unit =
        runBlocking {
            val notifyArgHover = assertNotNull(hoverAt("node {\n    notify('a')\n}", line = 1, character = 6))
            val notifyNamedHover = assertNotNull(hoverAt("node {\n    notify channel: 'c'\n}", line = 1, character = 6))
            val evaluateTwoArgsHover = assertNotNull(
                hoverAt("node {\n    evaluate('a', 'b')\n}", line = 1, character = 6),
            )
            val topLevelNotifyText = hoverText("notify()", line = 0, character = 2)
            val closureNotifyText = hoverText("node {\n    notify()\n}", line = 1, character = 6)
            val topLevelPrintText = hoverText("print('a')", line = 0, character = 2)
            val closurePrintText = hoverText("node {\n    print('a')\n}", line = 1, character = 6)

            assertTrue(
                isVarsHover(notifyArgHover.contents?.right?.value, "notify"),
                "notify('a') should show Jenkins Shared Library hover: ${notifyArgHover.contents?.right?.value}",
            )
            assertEquals(Range(Position(1, 4), Position(1, 4 + "notify".length)), notifyArgHover.range)

            assertTrue(
                isVarsHover(notifyNamedHover.contents?.right?.value, "notify"),
                "notify channel: 'c' should show Jenkins Shared Library hover: " +
                    "${notifyNamedHover.contents?.right?.value}",
            )
            assertEquals(Range(Position(1, 4), Position(1, 4 + "notify".length)), notifyNamedHover.range)

            assertTrue(
                isVarsHover(evaluateTwoArgsHover.contents?.right?.value, "evaluate"),
                "evaluate('a', 'b') should show Jenkins Shared Library hover: " +
                    "${evaluateTwoArgsHover.contents?.right?.value}",
            )
            assertEquals(Range(Position(1, 4), Position(1, 4 + "evaluate".length)), evaluateTwoArgsHover.range)

            assertFalse(
                isJenkinsStepOrVarsHover(topLevelNotifyText),
                "notify() must resolve to Object.notify(), not vars/notify: $topLevelNotifyText",
            )
            assertTrue(
                topLevelNotifyText?.contains("java.lang.Object") == true &&
                    topLevelNotifyText.contains("notify()"),
                "notify() hover should resolve to Object.notify(): $topLevelNotifyText",
            )
            assertFalse(
                isJenkinsStepOrVarsHover(closureNotifyText),
                "node { notify() } must not show vars/notify hover: $closureNotifyText",
            )

            assertFalse(
                isJenkinsStepOrVarsHover(topLevelPrintText),
                "print('a') must stay a script method call, not vars/print: $topLevelPrintText",
            )
            assertTrue(
                topLevelPrintText?.contains("groovy.lang.Script") == true &&
                    topLevelPrintText.contains("print("),
                "print('a') hover should resolve to Script.print(Object): $topLevelPrintText",
            )
            assertFalse(
                isJenkinsStepOrVarsHover(closurePrintText),
                "node { print('a') } must not show vars/print hover: $closurePrintText",
            )
        }

    private fun isStepHover(text: String?, name: String): Boolean =
        text?.startsWith("Jenkins Step\n") == true && text.contains("$name(")

    private fun isVarsHover(text: String?, name: String): Boolean =
        text?.startsWith("Jenkins Shared Library\n") == true && text.contains("$name(")

    private fun isJenkinsStepOrVarsHover(text: String?): Boolean =
        text?.startsWith("Jenkins Step\n") == true || text?.startsWith("Jenkins Shared Library\n") == true

    private fun isJenkinsHover(text: String?): Boolean =
        isJenkinsStepOrVarsHover(text) || text?.startsWith("Declarative ") == true

    private fun isParameterHover(text: String?): Boolean =
        text?.lines()?.firstOrNull()?.contains(" · Parameter") == true

    private suspend fun hoverAt(content: String, line: Int, character: Int): Hover? {
        val uri = workspaceRoot.resolve("case${documents++}/Jenkinsfile").toUri().toString()
        val textDoc = TextDocumentItem().apply {
            this.uri = uri
            languageId = "groovy"
            version = 1
            text = content
        }
        serverHandle!!.server.textDocumentService.didOpen(
            DidOpenTextDocumentParams().apply { textDocument = textDoc },
        )
        val params = HoverParams().apply {
            textDocument = TextDocumentIdentifier(uri)
            position = Position(line, character)
        }
        return serverHandle!!.server.textDocumentService.hover(params).get()
    }

    private suspend fun hoverText(content: String, line: Int, character: Int): String? =
        hoverAt(content, line, character)?.contents?.right?.value
}
