// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CompilationWorkTest {
    private val parser = GroovyParserFacade()
    private val uri = URI.create("file:///private/Requested.groovy")

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `one simple conversion performs one compiler attempt and one completed AST build`() {
        val work = assertNotNull(parser.parse(ParseRequest(uri, "class Secret {}")).compilationWork)

        assertEquals(1L, work.compilerAttempts)
        assertEquals(1L, work.astBuildsStarted)
        assertEquals(1L, work.astBuildsCompleted)
        assertEquals(0L, work.stubRetries)
        assertEquals(0L, work.exclusionRetries)
        assertEquals(0L, work.conversionRetries)
        assertEquals(0L, work.overflowRetries)
    }

    @Test
    fun `missing class retries are counted as actual compiler attempts`() {
        val result = parser.parse(
            ParseRequest(uri, "class Uses { MissingThing value }", compilePhase = Phases.CANONICALIZATION),
        )
        val work = assertNotNull(result.compilationWork)

        assertTrue(result.outcome.stubbedClasses.isNotEmpty())
        assertEquals(2L, work.compilerAttempts)
        assertEquals(1L, work.stubRetries)
        assertTrue(work.astBuildsStarted >= 2L)
        assertTrue(work.astBuildsCompleted <= work.astBuildsStarted)
    }

    @Test
    fun `excluding a broken companion records its retry`() {
        val broken = tempDir.resolve("Broken.groovy").also { it.toFile().writeText("class Broken { void m( }") }
        val request = ParseRequest(
            uri,
            "class Uses {}",
            workspaceSources = listOf(broken),
            compilePhase = Phases.CANONICALIZATION,
        )
        val result = parser.parse(request)
        val work = assertNotNull(result.compilationWork)

        assertEquals(1, result.outcome.excludedSources.size)
        assertEquals(1L, work.exclusionRetries)
        assertEquals(2L, work.compilerAttempts)
    }

    @Test
    fun `conversion fallback is counted separately`() {
        val result = parser.parse(
            ParseRequest(uri, "@groovy.util.logging.Slf4j class Broken {}", compilePhase = Phases.CANONICALIZATION),
        )
        val work = assertNotNull(result.compilationWork)

        assertEquals(com.github.albertocavalcante.nativeapi.Fallback.COMPILATION_FAILED, result.outcome.fallback)
        assertEquals(1L, work.conversionRetries)
        assertEquals(2L, work.compilerAttempts)
    }

    @Test
    fun `overflow isolation retry counts only attempts actually started`() {
        var checks = 0
        val result = parser.parse(
            ParseRequest(
                uri,
                "class Fine {}",
                openSources = mapOf(URI.create("file:///private/Other.groovy") to "class Other {}"),
                checkCancelled = { if (++checks == 2 || checks == 4) throw StackOverflowError() },
            ),
        )
        val work = assertNotNull(result.compilationWork)

        assertEquals(com.github.albertocavalcante.nativeapi.Fallback.STACK_OVERFLOW, result.outcome.fallback)
        assertEquals(2L, work.compilerAttempts)
        assertEquals(1L, work.overflowRetries)
    }

    @Test
    fun `concurrent parses keep their work separate`() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val jobs = (1..2).map { index ->
                executor.submit<com.github.albertocavalcante.nativeapi.CompilationWork> {
                    assertNotNull(parser.parse(ParseRequest(uri, "class Item$index {}")).compilationWork)
                }
            }
            jobs.forEach { job ->
                val work = job.get(30, TimeUnit.SECONDS)
                assertEquals(1L, work.compilerAttempts)
                assertEquals(1L, work.astBuildsStarted)
                assertEquals(1L, work.astBuildsCompleted)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `nesting guard reports known zero work without retaining input`() {
        val result = parser.parse(ParseRequest(uri, "(".repeat(20), maxNesting = 5))
        val work = assertNotNull(result.compilationWork)

        assertEquals(0L, work.compilerAttempts)
        assertEquals(0L, work.astBuildsStarted)
        assertEquals(0L, work.astBuildsCompleted)
        assertFalse(work.toString().contains("private"))
    }
}
