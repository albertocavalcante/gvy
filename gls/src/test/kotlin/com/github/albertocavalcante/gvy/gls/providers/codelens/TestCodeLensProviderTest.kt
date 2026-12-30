// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codelens

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.junit.JUnit5TestDetector
import com.github.albertocavalcante.gvy.junit4.JUnit4TestDetector
import com.github.albertocavalcante.gvy.testing.api.TestFrameworkDetector
import com.github.albertocavalcante.gvy.testing.registry.TestFrameworkRegistry
import com.github.albertocavalcante.gvy.testing.spock.SpockTestDetector
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class TestCodeLensProviderTest {
    @Test
    fun `JUnit 5 test keeps its lenses when a same-line helper is overloaded`(): Unit = runBlocking {
        assertJUnitOverloadLenses(JUnit5TestDetector(), "org.junit.jupiter.api.Test")
    }

    @Test
    fun `JUnit 4 test keeps its lenses when a same-line helper is overloaded`(): Unit = runBlocking {
        assertJUnitOverloadLenses(JUnit4TestDetector(), "org.junit.Test")
    }

    @Test
    fun `helper class in JUnit 5 test file receives no CodeLenses`(): Unit = runBlocking {
        assertHelperClassHasNoLenses(JUnit5TestDetector(), "org.junit.jupiter.api.Test")
    }

    @Test
    fun `helper class in JUnit 4 test file receives no CodeLenses`(): Unit = runBlocking {
        assertHelperClassHasNoLenses(JUnit4TestDetector(), "org.junit.Test")
    }

    @Test
    fun `TestNG class receives no JUnit CodeLenses`(): Unit = runBlocking {
        val uri = URI.create("file:///TestNgSample.groovy")
        val source = """
            import org.testng.annotations.Test
            class TestNgSample {
                @Test
                void works() {}
            }
        """.trimIndent()
        val compiler = GroovyCompilationService()
        try {
            compiler.compile(uri, source, compilePhase = Phases.CONVERSION)
            val registry = TestFrameworkRegistry().apply {
                register(JUnit5TestDetector())
                register(JUnit4TestDetector())
            }
            val lenses = TestCodeLensProvider(compiler, registry).provideCodeLenses(uri)
            assertTrue(lenses.isEmpty(), "Expected no JUnit CodeLenses for TestNG class, got: $lenses")
        } finally {
            compiler.shutdown()
        }
    }

    private suspend fun assertHelperClassHasNoLenses(detector: TestFrameworkDetector, testAnnotation: String) {
        val uri = URI.create("file:///HelperAndTest.groovy")
        val source = """
            import $testAnnotation
            class HelperDto {
                String name
            }
            class RealTest {
                @Test void works() {}
            }
        """.trimIndent()
        val compiler = GroovyCompilationService()
        try {
            compiler.compile(uri, source, compilePhase = Phases.CONVERSION)
            val registry = TestFrameworkRegistry().apply { register(detector) }
            val lenses = TestCodeLensProvider(compiler, registry).provideCodeLenses(uri)
            assertEquals(6, lenses.size)
            assertTrue(lenses.none { it.range.start.line in 1..3 }, "HelperDto must not receive CodeLenses: $lenses")
            assertEquals(3, lenses.count { it.range.start.line == 4 })
            assertEquals(3, lenses.count { it.range.start.line == 5 })
        } finally {
            compiler.shutdown()
        }
    }

    @Test
    fun `JUnit 3 style test keeps its lenses when a same-line helper is overloaded`(): Unit = runBlocking {
        val uri = URI.create("file:///LegacyOverloadedTest.groovy")
        val source = """
            class LegacyOverloadedTest extends junit.framework.TestCase {
                void testSample(int n) {}; void testSample() {}
            }
        """.trimIndent()
        val compiler = GroovyCompilationService()
        try {
            compiler.compile(uri, source, compilePhase = Phases.CONVERSION)
            val registry = TestFrameworkRegistry().apply { register(JUnit4TestDetector()) }
            val lenses = TestCodeLensProvider(compiler, registry).provideCodeLenses(uri)
            val methodLenses = lenses.filter { it.range.start.line == 1 }
            assertEquals(3, methodLenses.size)
            val row = source.lines()[1]
            assertTrue(methodLenses.all { it.range.start.character > row.indexOf(';') })
        } finally {
            compiler.shutdown()
        }
    }

    private suspend fun assertJUnitOverloadLenses(detector: TestFrameworkDetector, testAnnotation: String) {
        val uri = URI.create("file:///OverloadedTest.groovy")
        val source = """
            import $testAnnotation
            class OverloadedTest {
                void sample(int n) {}; @Test void sample() {}
            }
        """.trimIndent()
        val compiler = GroovyCompilationService()
        try {
            compiler.compile(uri, source, compilePhase = Phases.CONVERSION)
            val registry = TestFrameworkRegistry().apply { register(detector) }
            val lenses = TestCodeLensProvider(compiler, registry).provideCodeLenses(uri)
            val methodLenses = lenses.filter { it.range.start.line == 2 }
            assertEquals(3, methodLenses.size)
            val row = source.lines()[2]
            assertTrue(methodLenses.all { it.range.start.character > row.indexOf(';') })
        } finally {
            compiler.shutdown()
        }
    }

    @Test
    fun `overloaded features on the same row keep separate declaration tokens`(): Unit = runBlocking {
        val uri = URI.create("file:///OverloadedSpec.groovy")
        val source = """
            import spock.lang.Specification
            class OverloadedSpec extends Specification {
                def sample() { expect: true }; def sample(int n) { expect: n > 0 }
                def helper() { 1 }; def helper(int n) { expect: n > 0 }
            }
        """.trimIndent()
        val compiler = GroovyCompilationService()
        try {
            compiler.compile(uri, source, compilePhase = Phases.CONVERSION)
            val registry = TestFrameworkRegistry().apply { register(SpockTestDetector()) }
            val lenses = TestCodeLensProvider(compiler, registry).provideCodeLenses(uri)
            val starts = lenses.filter { it.command.title == "$(play) Run" }.map { it.range.start.character }
            val line = source.lines()[2]
            val feature = source.lines()[3].lastIndexOf("def")
            assertEquals(listOf(line.indexOf("def"), line.lastIndexOf("def"), feature), starts)
        } finally {
            compiler.shutdown()
        }
    }

    @Test
    fun `should provide Run and Debug CodeLenses for Spock features`(): Unit = runBlocking {
        val uri = URI.create("file:///MySpec.groovy")
        val content = """
            package com.example
            import spock.lang.Specification
            class MySpec extends Specification {
                /* 😀 */ def "should work"() {
                    expect: true
                }
            }
        """.trimIndent()

        // Use CONVERSION phase to preserve statement labels (required for Spock block detection)
        // and avoid Spock class resolution issues (Spock not on test classpath)
        val realService = GroovyCompilationService()
        realService.compile(uri, content, compilePhase = Phases.CONVERSION)

        // Production registers detectors in GroovyLanguageServer; this test owns an isolated registry.
        val registry = TestFrameworkRegistry().apply { register(SpockTestDetector()) }
        val provider = TestCodeLensProvider(realService, registry)
        val codeLenses = provider.provideCodeLenses(uri)

        // Should have CodeLenses (the exact count depends on if we're generating class-level too)
        assertTrue(codeLenses.isNotEmpty(), "Expected at least some CodeLenses but got none")

        // Find method-level CodeLens
        val runCodeLens = codeLenses.find { it.command.title.contains("Run") && !it.command.title.contains("All") }
        val debugCodeLens = codeLenses.find { it.command.title.contains("Debug") && !it.command.title.contains("All") }

        assertNotNull(runCodeLens, "Expected to find a 'Run' CodeLens")
        assertNotNull(debugCodeLens, "Expected to find a 'Debug' CodeLens")

        assertEquals("groovy.test.run", runCodeLens!!.command.command)
        assertEquals("groovy.test.debug", debugCodeLens!!.command.command)
        val anchors = codeLenses.map {
            val (start, end) = it.range.start to it.range.end
            assertEquals(start.line, end.line)
            content.lines()[start.line].substring(start.character, end.character)
        }
        assertEquals(listOf("class", "class", "class", "def", "def", "def"), anchors)
    }

    @Test
    fun `provideCodeLenses uses classpath lease instead of parseResult compilationUnit classLoader`(): Unit =
        runBlocking {
            val uri = URI.create("file:///LeaseSpec.groovy")
            val source = """
                import spock.lang.Specification
                class LeaseSpec extends Specification {
                    def "works without compile loader"() {
                        expect: true
                    }
                }
            """.trimIndent()
            val compiler = GroovyCompilationService()
            try {
                compiler.compile(uri, source, compilePhase = Phases.CONVERSION)
                val realSnapshot = checkNotNull(compiler.getCompiledSnapshot(uri))
                val forbiddenUnit = mockk<CompilationUnit>()
                val detachedSnapshot = realSnapshot.copy(
                    parseResult = realSnapshot.parseResult.copy(compilationUnit = forbiddenUnit),
                )
                val registry = TestFrameworkRegistry().apply { register(SpockTestDetector()) }
                val provider = TestCodeLensProvider(compiler, registry)

                val lenses = provider.provideCodeLenses(uri, detachedSnapshot, provider.captureDetectors())

                assertTrue(lenses.isNotEmpty(), "Expected Spock CodeLenses using leased classpath loader")
                verify(exactly = 0) { forbiddenUnit.classLoader }
            } finally {
                compiler.shutdown()
            }
        }
}
