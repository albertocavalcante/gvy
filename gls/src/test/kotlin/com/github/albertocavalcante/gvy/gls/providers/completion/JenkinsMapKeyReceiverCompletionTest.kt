// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.project.JenkinsProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies Jenkins map-key completions respect receiver ownership and local/class/script shadowing.
 */
class JenkinsMapKeyReceiverCompletionTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var coroutineScope: CoroutineScope
    private lateinit var strategyRegistry: ProjectStrategyRegistry

    @BeforeEach
    fun setUp(): Unit = runBlocking {
        coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        compilationService = GroovyCompilationService()
        compilationService.workspaceManager.initializeWorkspace(tempDir)

        val jenkinsStrategy = JenkinsProjectStrategy(coroutineScope)
        strategyRegistry = ProjectStrategyRegistry()
        strategyRegistry.register(jenkinsStrategy)
        compilationService.workspaceManager.setStrategyRegistry(strategyRegistry)

        val config = ServerConfiguration(
            jenkinsConfig = JenkinsConfiguration(
                filePatterns = listOf("**/Jenkinsfile", "**/Jenkinsfile.*"),
            ),
        )
        strategyRegistry.selectStrategies(tempDir, config)
        jenkinsStrategy.initialize(tempDir, config)
        jenkinsStrategy.awaitInitialization()
    }

    @AfterEach
    fun tearDown() {
        strategyRegistry.shutdown()
        coroutineScope.cancel()
    }

    @Test
    fun `qualified calls do not offer Jenkins step map keys`(): Unit = runTest {
        val shKeys = completeAt("node {\n    myClient.sh()\n}", line = 1, character = 16).propertyLabels()
        val timeoutKeys = completeAt("node {\n    myClient.timeout()\n}", line = 1, character = 21).propertyLabels()
        val commandKeys = completeAt("node {\n    myClient.sh 'ls' \n}", line = 1, character = 21).propertyLabels()
        val nestedKeys = completeAt("node {\n    sh(myClient.bar())\n}", line = 1, character = 20).propertyLabels()

        assertFalse("returnStdout:" in shKeys, "myClient.sh() must not offer sh keys: $shKeys")
        assertFalse("script:" in shKeys, "myClient.sh() must not offer sh keys: $shKeys")
        assertFalse("time:" in timeoutKeys, "myClient.timeout() must not offer timeout keys: $timeoutKeys")
        assertFalse("returnStdout:" in commandKeys, "myClient.sh 'ls' must not offer sh keys: $commandKeys")
        assertFalse("returnStdout:" in nestedKeys, "sh(myClient.bar(|)) must not leak sh keys: $nestedKeys")
    }

    @Test
    fun `shadowed methods, locals, and non-script classes do not offer Jenkins map keys`(): Unit = runTest {
        val methodShadow = completeAt(
            "def sh(Map args) {}\nnode {\n    sh()\n}",
            line = 2,
            character = 7,
        ).propertyLabels()
        val localShadow = completeAt(
            "def sh = { Map args -> }\nnode {\n    sh()\n}",
            line = 2,
            character = 7,
        ).propertyLabels()
        val classCall = completeAt(
            "class Helper {\n    void run() {\n        sh()\n    }\n}",
            line = 2,
            character = 11,
        ).propertyLabels()

        assertFalse("returnStdout:" in methodShadow, "def sh() shadowed step keys: $methodShadow")
        assertFalse("returnStdout:" in localShadow, "def sh = {} shadowed step keys: $localShadow")
        assertFalse("returnStdout:" in classCall, "non-script class sh() is not a step: $classCall")
    }

    @Test
    fun `steps and this receivers keep Jenkins step map key completions`(): Unit = runTest {
        val stepsKeys = completeAt("def run(steps) {\n    steps.sh()\n}", line = 1, character = 13).propertyLabels()
        val classStepsKeys = completeAt(
            "class Helper {\n    def steps\n    void run() {\n        steps.sh()\n    }\n}",
            line = 3,
            character = 17,
        ).propertyLabels()
        val thisKeys = completeAt("node {\n    this.sh()\n}", line = 1, character = 12).propertyLabels()

        assertTrue("returnStdout:" in stepsKeys && "script:" in stepsKeys, "steps.sh keys: $stepsKeys")
        assertTrue(
            "returnStdout:" in classStepsKeys && "script:" in classStepsKeys,
            "class steps.sh keys: $classStepsKeys",
        )
        assertTrue("returnStdout:" in thisKeys && "script:" in thisKeys, "this.sh keys: $thisKeys")
    }

    private suspend fun completeAt(code: String, line: Int, character: Int): List<CompletionItem> {
        val jenkinsfile = tempDir.resolve("Jenkinsfile")
        Files.writeString(jenkinsfile, code)
        return CompletionProvider.getContextualCompletions(
            uri = jenkinsfile.toUri().toString(),
            line = line,
            character = character,
            compilationService = compilationService,
            semanticResolver = mockk(relaxed = true),
            content = code,
        )
    }

    private fun List<CompletionItem>.propertyLabels(): Set<String> =
        filter { it.kind == CompletionItemKind.Property }.map { it.label }.toSet()
}
