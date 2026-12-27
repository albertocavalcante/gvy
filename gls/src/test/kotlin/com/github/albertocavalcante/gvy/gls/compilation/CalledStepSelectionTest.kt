// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalledStepSelectionTest {
    @TempDir
    lateinit var root: Path

    private val facts = InteractiveSourceFacts()
    private val requests = mutableListOf<ParseRequest>()
    private val manager = WorkerSessionManager(object : WorkerSession {
        private val parser = GroovyParserFacade()
        override fun parse(request: ParseRequest): ParseResult {
            requests.add(request)
            return parser.parse(request)
        }
    }) { error("unused") }

    private fun step() = Files.writeString(
        Files.createDirectories(root.resolve("vars")).resolve("deploy.groovy"),
        "def call(Map options) { println options }",
    )

    private fun select(
        step: Path,
        text: String,
        extra: List<Path> = emptyList(),
        overlay: String? = null,
    ): ParseRequest {
        val target = root.resolve("vars/build.groovy")
        val request = ParseRequest(
            uri = target.toUri(),
            content = text,
            defaultStarImports = JenkinsDefaultImports.STAR_IMPORTS,
            workspaceSources = listOf(target, step) + extra,
            openSources = overlay?.let { mapOf(step.toUri() to it) }.orEmpty(),
        )
        val result = facts.parse(request, facts.captureWorker(manager))
        result.compilationUnit.classLoader.close()
        return requests.last()
    }

    @Test
    fun `called step stays locatable and an edit to a constructor restores eager input`() {
        val step = step()
        val call = select(step, "deploy(region: 'test')")
        assertTrue(call.workspaceSources.isEmpty())
        val locate = assertNotNull(call.workspaceClassLocator)
        assertEquals(listOf(step), locate("deploy"))
        assertEquals(emptyList(), locate("other.deploy"))
        for (text in listOf("new /* note */ deploy()", "deploy value", "deploy.run()", "import deploy as D\nnew D()")) {
            assertEquals(listOf(step), select(step, text).workspaceSources, text)
        }
        val again = select(step, "deploy region: 'prod'")
        assertTrue(again.workspaceSources.isEmpty())
        Files.writeString(step, "class deploy { }")
        assertEquals(listOf(step), select(step, "deploy()").workspaceSources)
    }

    @Test
    fun `type references in companions retain the class and preserve source order`() {
        val step = step()
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper { deploy field }")
        val selected = select(step, "Helper h\ndeploy()", listOf(helper))
        assertEquals(listOf(step, helper), selected.workspaceSources)
        assertNull(selected.workspaceClassLocator)
    }

    @Test
    fun `never defer an open script or one with a namesake`() {
        val step = step()
        val overlay = "def call() { println 'open' }"
        val open = select(step, "deploy()", overlay = overlay)
        assertEquals(overlay, open.openSources[step.toUri()])
        assertNull(open.workspaceClassLocator)
        val duplicate = Files.writeString(root.resolve("Other.groovy"), "class deploy {}")
        val selected = select(step, "deploy()", listOf(duplicate))
        assertEquals(listOf(step, duplicate), selected.workspaceSources)
        assertNull(selected.workspaceClassLocator)
    }

    @Test
    fun `canonical step calls keep the same diagnostics and binding with fewer workspace trees`() {
        val step = step()
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper { String value }")
        val request = ParseRequest(
            uri = root.resolve("vars/build.groovy").toUri(),
            content = "import Helper\nHelper h = new Helper()\ndeploy(region: h.value)",
            workspaceSources = listOf(step, helper),
            defaultStarImports = JenkinsDefaultImports.STAR_IMPORTS,
            compilePhase = ParseOutcome().requestedPhase,
        )
        val worker = facts.captureWorker(manager)
        val eager = worker.parse(request)
        try {
            val selected = facts.parse(request, worker)
            try {
                assertEquals(eager.diagnostics, selected.diagnostics)
                assertEquals(eager.outcome, selected.outcome)
                assertEquals(request.compilePhase, selected.outcome.achievedPhase)
                for (parsed in listOf(eager, selected)) {
                    val bound = assertNotNull(parsed.ast).imports.single().type.redirect()
                    assertEquals(helper.toString(), bound.module.context.name)
                    assertEquals("java.lang.String", bound.getField("value").type.name)
                }
                val before = assertNotNull(eager.compilationWork)
                val after = assertNotNull(selected.compilationWork)
                assertEquals(before.compilerAttempts, after.compilerAttempts)
                assertEquals(before.stubRetries, after.stubRetries)
                assertEquals(2L, before.astOrigins?.workspace)
                assertEquals(1L, after.astOrigins?.workspace)
                assertEquals(before.astBuildsCompleted - 1, after.astBuildsCompleted)
            } finally {
                selected.compilationUnit.classLoader.close()
            }
        } finally {
            eager.compilationUnit.classLoader.close()
        }
    }

    @Test
    fun `ordinary vars and competing binary or root inputs keep the eager path`() {
        val step = step()
        val caller = root.resolve("vars/build.groovy")
        val request = ParseRequest(uri = caller.toUri(), content = "deploy()", workspaceSources = listOf(step))
        val binary = Files.createDirectory(root.resolve("classes"))
        Files.createFile(binary.resolve("deploy.class"))
        val sourceRoot = Files.createDirectory(root.resolve("src"))
        Files.writeString(sourceRoot.resolve("deploy.groovy"), "class deploy {}")
        val jenkins = request.copy(defaultStarImports = JenkinsDefaultImports.STAR_IMPORTS)
        for (variant in listOf(
            request,
            request.copy(defaultStarImports = listOf("example")),
            jenkins.copy(classpath = listOf(binary)),
            jenkins.copy(sourceRoots = listOf(sourceRoot)),
            jenkins.copy(defaultImports = listOf("example.deploy")),
        )) {
            facts.parse(variant, facts.captureWorker(manager)).compilationUnit.classLoader.close()
            assertEquals(listOf(step), requests.last().workspaceSources)
            assertNull(requests.last().workspaceClassLocator)
        }
    }

    @Test
    fun `a step set larger than the locator budget stays eager`() {
        val directory = Files.createDirectories(root.resolve("vars"))
        val steps = (1..33).map { Files.writeString(directory.resolve("step$it.groovy"), "def call() {}") }
        val text = (1..33).joinToString("\n") { "step$it()" }
        val selected = select(steps.first(), text, steps.drop(1))
        assertEquals(steps, selected.workspaceSources)
        assertNull(selected.workspaceClassLocator)
    }

    @Test
    fun `cancelled selection does not dispatch a workspace compile`() {
        val step = step()
        val request = ParseRequest(
            uri = root.resolve("vars/build.groovy").toUri(),
            content = "deploy()",
            workspaceSources = listOf(step),
            defaultStarImports = JenkinsDefaultImports.STAR_IMPORTS,
            checkCancelled = { throw CancellationException("cancel selection") },
        )
        assertFailsWith<CancellationException> { facts.parse(request, facts.captureWorker(manager)) }
        assertTrue(requests.isEmpty())
    }
}
