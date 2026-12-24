// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.project.JenkinsProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionSource
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetOrigin
import com.github.albertocavalcante.gvy.gls.version.isSharedLibrarySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #3155: files that Jenkins runs are checked against Groovy 2.4.21; the same code in a Groovy 4 project is not. */
class JenkinsTargetVersionTest {
    @TempDir
    lateinit var root: Path

    private lateinit var scope: CoroutineScope
    private lateinit var registry: ProjectStrategyRegistry
    private lateinit var service: GroovyCompilationService
    private val observed = mutableListOf<TargetGroovyVersion?>()

    private val lambda = "node {\n  [1].each(x -> x)\n}\n"

    @BeforeEach
    fun setUp(): Unit = runBlocking {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        service = GroovyCompilationService()
        service.workspaceManager.initializeWorkspace(root)
        val strategy = JenkinsProjectStrategy(scope)
        registry = ProjectStrategyRegistry()
        registry.register(strategy)
        service.workspaceManager.setStrategyRegistry(registry)
        val config = ServerConfiguration()
        registry.selectStrategies(root, config)
        strategy.initialize(root, config)
        service.targetObserver = { observed += it }
        select("4.0.33", GroovyVersionSource.DEPENDENCY)
    }

    @AfterEach
    fun tearDown() {
        registry.shutdown()
        scope.cancel()
    }

    private fun select(raw: String, source: GroovyVersionSource) {
        service.updateGroovySelection(GroovyVersionInfo(requireNotNull(GroovyVersion.parse(raw)), source), null)
    }

    private fun diagnosticsOf(file: Path, content: String = lambda): List<String> = runBlocking {
        Files.createDirectories(file.parent)
        service.compile(file.toUri(), content).diagnostics.mapNotNull { it.code?.left }
    }

    @Test
    fun `a Jenkinsfile with a lambda gets a groovy-version error in a Groovy 4 workspace`() {
        assertEquals(listOf("groovy-version"), diagnosticsOf(root.resolve("Jenkinsfile")))
        assertEquals(TargetOrigin.JENKINS, observed.last()?.origin)
    }

    @Test
    fun `the same code in a plain Groovy 4 file gets none`() {
        assertEquals(emptyList(), diagnosticsOf(root.resolve("app/Util.groovy")))
    }

    @Test
    fun `vars files are covered`() {
        assertEquals(
            listOf("groovy-version"),
            diagnosticsOf(root.resolve("vars/build.groovy"), "def call() { [1].each(x -> x) }\n"),
        )
    }

    @Test
    fun `shared library src files are covered`() {
        Files.createDirectories(root.resolve("vars"))
        val file = root.resolve("src/org/acme/Util.groovy")

        assertEquals(
            listOf("groovy-version"),
            diagnosticsOf(file, "package org.acme\nclass Util { static f() { [1].each(x -> x) } }\n"),
        )
    }

    @Test
    fun `an override changes the Jenkins target`() {
        select("4.0.33", GroovyVersionSource.OVERRIDE)

        assertEquals(emptyList(), diagnosticsOf(root.resolve("Jenkinsfile")))
        assertEquals(TargetOrigin.OVERRIDE, observed.last()?.origin)
    }

    @Test
    fun `src under a build tool layout is not a library`() {
        Files.createDirectories(root.resolve("src/main/groovy"))

        assertFalse(isSharedLibrarySource(root.resolve("src/main/groovy/A.groovy").toUri()))
        Files.createDirectories(root.resolve("vars"))
        assertTrue(isSharedLibrarySource(root.resolve("src/main/groovy/A.groovy").toUri()))
    }
}
