// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.project.JenkinsProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionSource
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetOrigin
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
        service.targetObserver = { target, _ -> observed += target }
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
    fun `a file compiled before the Jenkins project is recognised is not remembered as plain Groovy`() {
        service.workspaceManager.setStrategyRegistry(ProjectStrategyRegistry())
        assertEquals(emptyList(), diagnosticsOf(root.resolve("Jenkinsfile")))

        service.workspaceManager.setStrategyRegistry(registry)

        assertEquals(listOf("groovy-version"), diagnosticsOf(root.resolve("Jenkinsfile"), "$lambda\n"))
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
        Files.writeString(root.resolve("vars/build.groovy"), "def call() {}\n")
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
    fun `a Groovy 4 Gradle project with a vars yml file keeps its target`() {
        Files.createDirectories(root.resolve("vars"))
        Files.writeString(root.resolve("vars/main.yml"), "a: 1")
        Files.writeString(root.resolve("build.gradle"), "")

        assertEquals(emptyList(), diagnosticsOf(root.resolve("src/main/groovy/App.groovy")))
    }

    @Test
    fun `Gradle scripts have no target`() {
        assertEquals(emptyList(), diagnosticsOf(root.resolve("build.gradle"), "[1].each(x -> x)\n"))
        select("2.5.0", GroovyVersionSource.OVERRIDE)
        assertEquals(emptyList(), diagnosticsOf(root.resolve("settings.gradle"), "[1].each(x -> x)\n"))
    }

    @Test
    fun `a file outside the workspace root has no target without an override`() {
        select("2.5.0", GroovyVersionSource.DEPENDENCY)
        val elsewhere = Files.createTempDirectory("gvy-outside")
        try {
            assertEquals(emptyList(), diagnosticsOf(elsewhere.resolve("B.groovy")))
            select("2.5.0", GroovyVersionSource.OVERRIDE)
            assertEquals(listOf("groovy-version"), diagnosticsOf(elsewhere.resolve("B.groovy")))
        } finally {
            elsewhere.toFile().deleteRecursively()
        }
    }

    @Test
    fun `groovy mode groovy turns Jenkins targets off, jenkins turns them on for every file`() {
        service.updateServerConfiguration(ServerConfiguration(groovyMode = GroovyMode.GROOVY))
        assertEquals(emptyList(), diagnosticsOf(root.resolve("Jenkinsfile")))

        service.updateServerConfiguration(ServerConfiguration(groovyMode = GroovyMode.JENKINS))
        assertEquals(listOf("groovy-version"), diagnosticsOf(root.resolve("app/Util.groovy")))
    }
}
