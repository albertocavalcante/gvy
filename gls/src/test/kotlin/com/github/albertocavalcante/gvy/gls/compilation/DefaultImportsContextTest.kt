// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.project.JenkinsProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The default star imports of a Jenkins file are part of its compile context and its cache key. */
class DefaultImportsContextTest {
    @TempDir
    lateinit var root: Path

    private fun managerWith(strategy: ProjectStrategy): WorkspaceManager {
        val manager = WorkspaceManager()
        manager.updateWorkspaceModel(root, emptyList(), listOf(root))
        val registry = ProjectStrategyRegistry(listOf(strategy))
        registry.selectStrategies(root, ServerConfiguration())
        manager.setStrategyRegistry(registry)
        return manager
    }

    @Test
    fun `a Jenkinsfile compiles with the Jenkins imports and a plain file does not`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val jenkins = JenkinsProjectStrategy(scope)
            val config =
                ServerConfiguration(jenkinsConfig = JenkinsConfiguration(filePatterns = listOf("**/Jenkinsfile")))
            val manager = managerWith(jenkins)
            jenkins.initialize(root, config)
            val jenkinsfile = root.resolve("Jenkinsfile").toUri()
            val plain = root.resolve("Plain.groovy").toUri()

            val context = manager.compileContextFor(jenkinsfile, "")
            assertEquals(JenkinsDefaultImports.STAR_IMPORTS, context.defaultStarImports)
            assertNotEquals(manager.getConfigurationFingerprint(), context.fingerprint)
            assertEquals(context.fingerprint, manager.fingerprintFor(jenkinsfile))

            val ordinary = manager.compileContextFor(plain, "")
            assertEquals(emptyList(), ordinary.defaultStarImports)
            assertEquals(ordinary.fingerprint, manager.fingerprintFor(plain))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `changing the imports changes the key without a text edit`() {
        val owned = root.resolve("Jenkinsfile").toUri()
        val strategy = MutableImportsStrategy(owned)
        val manager = managerWith(strategy)

        strategy.imports = listOf("hudson.model")
        val before = manager.compileContextFor(owned, "same text")
        strategy.imports = listOf("hudson.model", "jenkins.model")
        val after = manager.compileContextFor(owned, "same text")

        assertNotEquals(before.fingerprint, after.fingerprint)
        assertNotEquals(before, after, "a compile started with the old imports is not current")
        assertEquals(after.fingerprint, manager.fingerprintFor(owned))
    }

    @Test
    fun `a file-pattern change without a text edit is not served from the old cache entry`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val service = GroovyCompilationService()
        try {
            service.workspaceManager.initializeWorkspace(root)
            val jenkins = JenkinsProjectStrategy(scope)
            val registry = ProjectStrategyRegistry(listOf(jenkins))
            service.workspaceManager.setStrategyRegistry(registry)
            val matching = ServerConfiguration(
                jenkinsConfig = JenkinsConfiguration(filePatterns = listOf("**/Jenkinsfile")),
            )
            registry.selectStrategies(root, matching)
            jenkins.initialize(root, matching)
            val uri = root.resolve("Jenkinsfile").toUri()
            val text = "@NonCPS\ndef build() {}"

            service.compile(uri, text)
            assertNotNull(service.getParseResult(uri), "cached under the Jenkins imports")

            jenkins.updateConfiguration(
                ServerConfiguration(jenkinsConfig = JenkinsConfiguration(filePatterns = listOf("**/Other"))),
            )

            assertNull(service.getParseResult(uri), "same text, new configuration: the old entry is not served")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `implicit star import finds a class declared under a different filename`(): Unit = runBlocking {
        val source = "package q\nclass Target { Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
        Files.writeString(root.resolve("Odd.groovy"), "package p\nclass Helper {}")
        val strategy = MutableImportsStrategy(target).apply { imports = listOf("p") }
        val registry = ProjectStrategyRegistry(listOf(strategy))
        registry.selectStrategies(root, ServerConfiguration())
        val service = GroovyCompilationService()
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.workspaceManager.setStrategyRegistry(registry)
            service.compile(target, source)
            val regular = assertNotNull(service.getParseResult(target))
            val transient = service.compileTransient(target, source)
            listOf(regular, transient).forEach { result ->
                val type = assertNotNull(result.ast).classes.single().getField("field").type.redirect()
                assertEquals("p.Helper", type.name)
                assertEquals("Odd.groovy", Path.of(type.module.context.name).fileName.toString())
            }
        } finally {
            service.shutdown()
        }
    }

    private class MutableImportsStrategy(private val owned: URI) : ProjectStrategy {
        private val current = AtomicReference<List<String>>(emptyList())
        var imports: List<String>
            get() = current.get()
            set(value) = current.set(value)

        override val id = "fake"
        override val displayName = "Fake"

        override fun canHandle(workspaceRoot: Path, config: ServerConfiguration) = true

        override suspend fun initialize(workspaceRoot: Path, config: ServerConfiguration): Job? = null

        override fun overridesClasspath(uri: URI) = uri == owned

        override fun defaultStarImportsFor(uri: URI) = if (uri == owned) imports else emptyList()
    }
}
