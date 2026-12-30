// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.project.JenkinsProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JenkinsDeclarativeCompletionTest {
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
    fun `unfinished interpolation finds globals without an additional compile`(): Unit = runTest {
        val compilation = compilationService
        val code = "node {\n    echo \"Build #${'$'}{current\n}"
        val uri = tempDir.resolve("Jenkinsfile").toUri()

        val labels = CompletionProvider.getContextualCompletions(
            uri.toString(),
            1,
            27,
            compilation,
            mockk(relaxed = true),
            code,
        ).map { it.label }

        assertTrue("currentBuild" in labels)
        assertEquals(1L, compilation.compilationStats().parseDispatches)
    }

    @Test
    fun `explicit Groovy mode suppresses Jenkins globals in unfinished interpolation`(): Unit = runTest {
        compilationService.updateServerConfiguration(ServerConfiguration(groovyMode = GroovyMode.GROOVY))
        val code = "node {\n    echo \"Build #${'$'}{current\n}"
        val uri = tempDir.resolve("Jenkinsfile").toUri().toString()
        val labels = CompletionProvider.getContextualCompletions(
            uri,
            1,
            27,
            compilationService,
            mockk(relaxed = true),
            code,
        ).map { it.label }

        assertFalse("currentBuild" in labels)
        assertFalse("env" in labels)
    }

    @Test
    fun `agent block should suggest agent types but not steps`(): Unit = runTest {
        val jenkinsfile = tempDir.resolve("Jenkinsfile")
        val code = """
            pipeline {
                agent {
                    
                }
            }
        """.trimIndent()
        Files.writeString(jenkinsfile, code)

        val uri = jenkinsfile.toUri().toString()
        val content = Files.readString(jenkinsfile)
        val completions = CompletionProvider.getContextualCompletions(
            uri = uri,
            line = 2,
            character = 12,
            compilationService = compilationService,
            semanticResolver = mockk(relaxed = true),
            content = content,
        )

        val labels = completions.map { it.label }
        assertTrue(labels.contains("docker"), "Agent block should suggest agent types")
        assertFalse(labels.contains("sh"), "Agent block should not suggest step names")
    }

    @Test
    fun `options block should suggest declarative options`(): Unit = runTest {
        val jenkinsfile = tempDir.resolve("Jenkinsfile")
        val code = """
            pipeline {
                options {
                    
                }
            }
        """.trimIndent()
        Files.writeString(jenkinsfile, code)

        val uri = jenkinsfile.toUri().toString()
        val content = Files.readString(jenkinsfile)
        val completions = CompletionProvider.getContextualCompletions(
            uri = uri,
            line = 2,
            character = 12,
            compilationService = compilationService,
            semanticResolver = mockk(relaxed = true),
            content = content,
        )

        val labels = completions.map { it.label }
        assertTrue(labels.contains("disableConcurrentBuilds"), "Options block should offer declarative options")
        assertFalse(labels.contains("sh"), "Options block should not suggest pipeline steps")
    }

    @Test
    fun `steps block should still suggest sh`(): Unit = runTest {
        val jenkinsfile = tempDir.resolve("Jenkinsfile")
        val code = """
            pipeline {
                stages {
                    stage('Build') {
                        steps {
                            
                        }
                    }
                }
            }
        """.trimIndent()
        Files.writeString(jenkinsfile, code)

        val uri = jenkinsfile.toUri().toString()
        val content = Files.readString(jenkinsfile)
        val completions = CompletionProvider.getContextualCompletions(
            uri = uri,
            line = 4,
            character = 16,
            compilationService = compilationService,
            semanticResolver = mockk(relaxed = true),
            content = content,
        )

        val labels = completions.map { it.label }
        assertTrue(labels.contains("sh"), "Steps block should still offer step completions")
    }

    @Test
    fun `post block should suggest post conditions`(): Unit = runTest {
        val jenkinsfile = tempDir.resolve("Jenkinsfile")
        val code = """
            pipeline {
                agent any
                stages {
                    stage('Build') {
                        steps {
                            sh 'echo hello'
                        }
                    }
                }
                post {
                    
                }
            }
        """.trimIndent()
        Files.writeString(jenkinsfile, code)

        val uri = jenkinsfile.toUri().toString()
        val content = Files.readString(jenkinsfile)
        val completions = CompletionProvider.getContextualCompletions(
            uri = uri,
            line = 10,
            character = 8,
            compilationService = compilationService,
            semanticResolver = mockk(relaxed = true),
            content = content,
        )

        val labels = completions.map { it.label }
        assertTrue(labels.contains("success"), "Post block should suggest 'success'")
        assertTrue(labels.contains("failure"), "Post block should suggest 'failure'")
        assertTrue(labels.contains("always"), "Post block should suggest 'always'")
        assertTrue(labels.contains("notBuilt"), "Post block should suggest 'notBuilt'")
        assertFalse(labels.contains("sh"), "Post block should not suggest pipeline steps")
    }

    @Test
    fun `multi-line and nested-paren stage headers should suggest stage directives`(): Unit = runTest {
        val multiLineStage = listOf(
            "pipeline {",
            "    stages {",
            "        stage(",
            "            'Build'",
            "        ) {",
            "            ",
            "        }",
            "    }",
            "}",
        ).joinToString("\n")
        val jenkinsfile = tempDir.resolve("Jenkinsfile")
        Files.writeString(jenkinsfile, multiLineStage)

        val multiLineLabels = CompletionProvider.getContextualCompletions(
            uri = jenkinsfile.toUri().toString(),
            line = 5,
            character = 12,
            compilationService = compilationService,
            semanticResolver = mockk(relaxed = true),
            content = multiLineStage,
        ).map { it.label }

        assertTrue(multiLineLabels.contains("steps"), "Multi-line stage should offer 'steps'")
        assertFalse(multiLineLabels.contains("sh"), "Multi-line stage should not offer pipeline steps directly")

        val nestedParenStage = listOf(
            "pipeline {",
            "    stages {",
            "        stage(getName()) {",
            "            ",
            "        }",
            "    }",
            "}",
        ).joinToString("\n")
        Files.writeString(jenkinsfile, nestedParenStage)

        val nestedParenLabels = CompletionProvider.getContextualCompletions(
            uri = jenkinsfile.toUri().toString(),
            line = 3,
            character = 12,
            compilationService = compilationService,
            semanticResolver = mockk(relaxed = true),
            content = nestedParenStage,
        ).map { it.label }

        assertTrue(nestedParenLabels.contains("steps"), "Nested-paren stage should offer 'steps'")
        assertFalse(nestedParenLabels.contains("sh"), "Nested-paren stage should not offer pipeline steps directly")
    }

    @Test
    @Disabled("TODO: Fix brittle completion logic (see issue)")
    fun `script block should suggest standard Groovy completions`(): Unit = runTest {
        val jenkinsfile = tempDir.resolve("Jenkinsfile")
        val code = """
            pipeline {
                agent any
                stages {
                    stage('Build') {
                        steps {
                            script {
                                
                            }
                        }
                    }
                }
            }
        """.trimIndent()
        Files.writeString(jenkinsfile, code)

        val uri = jenkinsfile.toUri().toString()
        val content = Files.readString(jenkinsfile)
        val completions = CompletionProvider.getContextualCompletions(
            uri = uri,
            line = 7,
            character = 20,
            compilationService = compilationService,
            semanticResolver = mockk(relaxed = true),
            content = content,
        )

        val labels = completions.map { it.label }
        assertTrue(labels.contains("println"), "Script block should suggest standard Groovy methods like 'println'")
        assertTrue(labels.contains("sh"), "Script block should still suggest pipeline steps")
    }
}
