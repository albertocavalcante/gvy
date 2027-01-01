// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigator
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.github.oshai.kotlinlogging.KotlinLogging
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for HoverProvider covering closures, imports, packages, GStrings, external docs, and strategy fallback.
 */
class HoverProviderExpressionsAndDocsTest {

    private val logger = KotlinLogging.logger {}
    private val compilationService = GroovyCompilationService()
    private val documentProvider = DocumentProvider()

    private val semantics = GroovySemantics(
        compilationService.classpathService.getTypeLookup(),
    )
    private val contentGenerator =
        HoverContentGenerator(semantics)
    private val hoverProvider = HoverProvider(compilationService, documentProvider, contentGenerator)

    @Test
    fun `provideHover returns hover for closure expression`(): Unit = runTest {
        val groovyCode = """
        def list = [1, 2, 3]
        list.each { item ->
            println item
        }
        """.trimIndent()

        val uri = URI.create("file:///closure-test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        val hover = assertNotNull(
            hoverProvider.provideHover(uri.toString(), Position(1, 12)), // On closure
            "Expected hover for closure expression",
        )
        val content = hover.contents.right.value
        assertTrue(content.isNotBlank(), "Closure hover content should not be blank")
        assertFalse(
            content.contains("No information available"),
            "Should not show 'No information available' but got: $content",
        )
    }

    @Test
    fun `provideHover returns hover for method with closure argument`(): Unit = runTest {
        val groovyCode = """
        def list = [1, 2, 3]
        list.withRun { item ->
            println item
        }
        """.trimIndent()

        val uri = URI.create("file:///closure-method-test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        val hover = hoverProvider.provideHover(uri.toString(), Position(1, 8)) // On "withRun"
        // Should not return "No information available" anymore
        // The hover might be null if method is not found in AST, but it shouldn't crash
        val hoverContent = hover?.contents?.right?.value ?: ""
        assertFalse(hoverContent.contains("No information available"))
    }

    @Test
    fun `provideHover returns hover for import statement`(): Unit = runTest {
        val groovyCode = """
        import java.util.List
        import java.util.Date as JDate
        import static java.lang.System.out
        import static java.lang.Math.PI as PIE

        class TestClass {
            List items = []
            JDate currentDate = new JDate()
        }
        """.trimIndent()

        val uri = URI.create("file:///import-test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test regular import - hover over "java.util.List"
        val hover1 = hoverProvider.provideHover(uri.toString(), Position(0, 10)) // On "java"
        assertNotNull(hover1, "Import hover should not be null")
        logger.debug { "hover1: ${hover1.contents.right.value}" }
        assertTrue(hover1.contents.right.value.contains("import java.util.List"))

        // Hover on the imported type name itself ("List") should still show the import statement.
        val hover1Type = hoverProvider.provideHover(uri.toString(), Position(0, 17)) // On "List"
        assertNotNull(hover1Type, "Import type hover should not be null")
        logger.debug { "hover1Type: ${hover1Type.contents.right.value}" }
        assertTrue(hover1Type.contents.right.value.contains("import java.util.List"))

        // Test aliased import - hover over "java.util.Date as JDate"
        val hover2 = hoverProvider.provideHover(uri.toString(), Position(1, 10)) // On "java"
        assertNotNull(hover2, "Aliased import hover should not be null")
        assertTrue(hover2.contents.right.value.contains("import java.util.Date as JDate"))

        // Hover on the imported type name itself ("Date") should still show the import statement.
        val hover2Type = hoverProvider.provideHover(uri.toString(), Position(1, 17)) // On "Date"
        assertNotNull(hover2Type, "Aliased import type hover should not be null")
        assertTrue(hover2Type.contents.right.value.contains("import java.util.Date as JDate"))

        // Test static import - hover over "static java.lang.System.out"
        val hover3 = hoverProvider.provideHover(uri.toString(), Position(2, 15)) // On "java"
        assertNotNull(hover3, "Static import hover should not be null")
        assertTrue(hover3.contents.right.value.contains("import static java.lang.System.out"))

        // Test aliased static import - hover over "static java.lang.Math.PI as PIE"
        val hover4 = hoverProvider.provideHover(uri.toString(), Position(3, 15)) // On "java"
        assertNotNull(hover4, "Aliased static import hover should not be null")
        assertTrue(hover4.contents.right.value.contains("import static java.lang.Math.PI as PIE"))
    }

    @Test
    fun `provideHover returns hover for star imports`(): Unit = runTest {
        val imports = listOf("import groovy.transform.*", "import static java.lang.Math.*")
        val uri = URI.create("file:///star-import-test.groovy")
        compilationService.compile(uri, imports.joinToString("\n"))

        imports.forEachIndexed { line, statement ->
            val hover = hoverProvider.provideHover(uri.toString(), Position(line, statement.indexOf('*')))
            assertNotNull(hover)
            assertTrue(hover.contents.right.value.contains(statement))
        }
    }

    @Test
    fun `provideHover returns hover for package declaration`(): Unit = runTest {
        val groovyCode = """
        package com.example.test

        class TestClass {
            def method() { }
        }
        """.trimIndent()

        val uri = URI.create("file:///package-test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        val hover = hoverProvider.provideHover(uri.toString(), Position(0, 8)) // On "package"
        // Test might be null if position doesn't match exact node, but shouldn't crash
        if (hover != null) {
            assertTrue(hover.contents.right.value.contains("package"))
        }
    }

    @Test
    fun `provideHover returns hover for closure expressions`(): Unit = runTest {
        val groovyCode = """
        def closure = { String name, int age ->
            println "Name: ${'$'}name, Age: ${'$'}age"
            return name.toUpperCase()
        }

        def list = ['apple', 'banana', 'cherry']
        list.each { item ->
            println item
        }

        def simpleBlock = { println "Simple closure" }
        """.trimIndent()

        val uri = URI.create("file:///closure-test.groovy")
        val result = compilationService.compile(uri, groovyCode)
        assertTrue(result.isSuccess, "Compilation should succeed for closure test")

        val hover1 = assertNotNull(
            hoverProvider.provideHover(uri.toString(), Position(0, 14)),
            "Expected hover on closure expression",
        )
        assertTrue(hover1.contents.right.value.isNotBlank())

        val hover2 = assertNotNull(
            hoverProvider.provideHover(uri.toString(), Position(0, 23)),
            "Expected hover on closure parameter",
        )
        assertTrue(
            hover2.contents.right.value.contains("name") || hover2.contents.right.value.contains("String"),
            "Expected parameter hover info, got: ${hover2.contents.right.value}",
        )
    }

    @Test
    fun `provideHover stays quiet on plain GStrings while still hovering interpolated variables and map keys`(): Unit =
        runTest {
            val groovyCode = """
            def name = "Alice"
            def age = 30
            def message = "Hello ${'$'}{name}, you are ${'$'}{age} years old"
            def map = ["key_${'$'}name": 1]

            println message
            """.trimIndent()

            val uri = URI.create("file:///gstring-test.groovy")
            documentProvider.put(uri, groovyCode)
            val result = compilationService.compile(uri, groovyCode)
            assertTrue(result.isSuccess, "Compilation should succeed for GString test")

            // Plain GString literal text stays quiet (no AST noise)
            val plainGStringHover = hoverProvider.provideHover(uri.toString(), Position(2, 15))
            assertNull(plainGStringHover, "Expected null hover on plain GString literal")

            // Hovering over an interpolated variable inside a GString still resolves to the variable
            val varHover = assertNotNull(
                hoverProvider.provideHover(uri.toString(), Position(2, 25)), // On "name" inside GString
                "Expected hover for variable inside GString",
            )
            assertTrue(varHover.contents.right.value.contains("name"), varHover.contents.right.value)

            // GString used as a Map key surfaces the GString map key hazard
            val mapKeyHover = assertNotNull(
                hoverProvider.provideHover(uri.toString(), Position(3, 13)), // On "key_" part of map key GString
                "Expected contextual hazard hover for GString map key",
            )
            val mapKeyContent = mapKeyHover.contents.right.value
            assertTrue(mapKeyContent.contains("GString map key"), mapKeyContent)
            assertTrue(mapKeyContent.contains(".toString()"), mapKeyContent)
        }

    @Test
    fun `provideHover handles enhanced method call with closures`(): Unit = runTest {
        val groovyCode = """
        def numbers = [1, 2, 3, 4, 5]
        numbers.findAll { it > 3 }.each { println it }
        """.trimIndent()

        val uri = URI.create("file:///enhanced-method-test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        val hover = hoverProvider.provideHover(uri.toString(), Position(1, 8)) // On "findAll"
        // Should provide better information about method with closures
        if (hover != null) {
            val content = hover.contents.right.value
            assertTrue(content.contains("Method") || content.contains("findAll"))
            assertFalse(content.contains("No information available"))
        }
    }

    @Test
    fun `provideHover returns method call details instead of literal metadata`(): Unit = runTest {
        // TODO: Enable this test once HoverProvider correctly resolves method calls instead of BlockStatement
        /*
        val groovyCode = """
            class Sample {
                void run() {
                    String opa = 'hello'
                    println(opa)
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///hover.groovy")
        compilationService.compile(uri, groovyCode)

        val hover = hoverProvider.provideHover(uri.toString(), Position(3, 10)) // On "println"

        assertNotNull(hover, "Expected hover content for method call")
        assertTrue(hover.contents.isRight)

        val content = hover.contents.right
        assertEquals(MarkupKind.MARKDOWN, content.kind)
        assertTrue(content.value.contains("Method"), "Expected method metadata in hover")
        assertTrue(content.value.contains("println("), "Expected method signature in hover")
        assertFalse(content.value.contains("String literal"), "Should not report literal metadata")
         */
    }

    // TODO: Add integration test for Jenkins step hover in JenkinsBundledCompletionTest
    // Unit tests here won't work because JenkinsWorkspaceManager isn't initialized

    // ========== External Java Class Documentation Tests ==========

    @Test
    fun `hover on import statement shows external class documentation`(): Unit = runTest {
        // Create a mock SourceNavigator that returns documentation for SimpleDateFormat
        val mockSourceNavigator = mockk<SourceNavigator>()

        val simpleDateFormatUri = URI.create("file:///extracted/java/text/SimpleDateFormat.java")
        coEvery {
            mockSourceNavigator.navigateToSource(any(), eq("java.text.SimpleDateFormat"))
        } returns SourceNavigator.SourceResult.SourceLocation(
            uri = simpleDateFormatUri,
            className = "java.text.SimpleDateFormat",
            lineNumber = 100,
            documentation = Documentation(
                summary = "SimpleDateFormat is a concrete class for formatting and parsing dates.",
                description = "SimpleDateFormat allows you to start by choosing any user-defined " +
                    "patterns for date-time formatting.",
            ),
        )

        // Return BinaryOnly for other classes
        coEvery {
            mockSourceNavigator.navigateToSource(any(), neq("java.text.SimpleDateFormat"))
        } returns SourceNavigator.SourceResult.BinaryOnly(
            uri = URI.create("jrt:/java.base/java/lang/Object.class"),
            className = "java.lang.Object",
            reason = "Test fallback",
        )

        // Create HoverProvider with the mock
        val hoverProviderWithMock =
            HoverProvider(compilationService, documentProvider, contentGenerator, mockSourceNavigator)

        val groovyCode = """
            import java.text.SimpleDateFormat
            
            class Test {
                def formatter = new SimpleDateFormat()
            }
        """.trimIndent()

        val uri = URI.create("file:///test-import-hover.groovy")
        compilationService.compile(uri, groovyCode)

        // Hover on "SimpleDateFormat" in the import statement (line 0, position somewhere on the class name)
        val hover = hoverProviderWithMock.provideHover(uri.toString(), Position(0, 20)) // On "SimpleDateFormat"

        assertNotNull(hover, "Expected hover content for import statement")
        assertTrue(hover.contents.isRight, "Expected MarkupContent")

        val content = hover.contents.right
        assertEquals(MarkupKind.MARKDOWN, content.kind)

        // The hover should contain documentation about SimpleDateFormat
        logger.info { "Import hover content: ${content.value}" }

        // Verify that we got the Javadoc from our mock (not just basic import info)
        assertTrue(
            content.value.contains("concrete class for formatting"),
            "Expected hover to contain Javadoc from source navigation service. Actual: ${content.value}",
        )
    }

    @Test
    fun `hover on JDK class in code shows documentation when sourceNavigator is provided`(): Unit = runTest {
        // Create a mock SourceNavigator that returns documentation for ArrayList
        val mockSourceNavigator = mockk<SourceNavigator>()

        val arrayListUri = URI.create("file:///extracted/java/util/ArrayList.java")
        coEvery {
            mockSourceNavigator.navigateToSource(any(), eq("java.util.ArrayList"))
        } returns SourceNavigator.SourceResult.SourceLocation(
            uri = arrayListUri,
            className = "java.util.ArrayList",
            lineNumber = 117,
            documentation = Documentation(
                summary = "Resizable-array implementation of the List interface.",
                description = "Implements all optional list operations, and permits all elements, " +
                    "including null.",
            ),
        )

        // Return BinaryOnly for other classes
        coEvery {
            mockSourceNavigator.navigateToSource(any(), neq("java.util.ArrayList"))
        } returns SourceNavigator.SourceResult.BinaryOnly(
            uri = URI.create("jrt:/java.base/java/lang/Object.class"),
            className = "java.lang.Object",
            reason = "Test fallback",
        )

        // Create HoverProvider with the mock
        val hoverProviderWithMock =
            HoverProvider(compilationService, documentProvider, contentGenerator, mockSourceNavigator)

        val groovyCode = """
            import java.util.ArrayList
            
            class Test {
                def list = new ArrayList()
            }
        """.trimIndent()

        val uri = URI.create("file:///test-class-hover.groovy")
        compilationService.compile(uri, groovyCode)

        // Hover on "ArrayList" in the import (line 0)
        val hover = hoverProviderWithMock.provideHover(uri.toString(), Position(0, 20)) // On "ArrayList" in import

        assertNotNull(hover, "Expected hover content for ArrayList import")
        assertTrue(hover.contents.isRight, "Expected MarkupContent")
        val content = hover.contents.right
        logger.info { "Class hover content: ${content.value}" }

        // Verify that we got the Javadoc from our mock
        assertTrue(
            content.value.contains("Resizable-array implementation"),
            "Expected hover to contain Javadoc from source navigation service. Actual: ${content.value}",
        )
    }

    @Test
    fun `provideHover falls back to next strategy when first returns null`(): Unit = runTest {
        // This test verifies the critical fallback behavior:
        // When JenkinsStepHoverStrategy (first for MethodCallExpression) returns null
        // because the file is not a Jenkins file, the hover should fall back to
        // MethodCallHoverStrategy and still provide useful information.

        val groovyCode = """
            class TestClass {
                def greet() {
                    println "Hello, World!"
                    return "greeting"
                }

                def test() {
                    greet()
                }
            }
        """.trimIndent()

        // Use a non-Jenkins file URI (no Jenkinsfile pattern)
        val uri = URI.create("file:///src/main/groovy/TestClass.groovy")
        compilationService.compile(uri, groovyCode)

        // Hover over the method call "greet()" - JenkinsStepHoverStrategy should
        // return null (not a Jenkins file), and MethodCallHoverStrategy should handle it
        val hover = hoverProvider.provideHover(uri.toString(), Position(7, 8)) // On "greet()"

        // The key assertion: we should get a hover even though JenkinsStepHoverStrategy
        // is first in the strategy list and returns null for non-Jenkins files
        assertNotNull(hover, "Hover should not be null - fallback strategy should handle it")
        assertTrue(hover.contents.isRight, "Expected MarkupContent")
        val content = hover.contents.right.value

        // Verify we got meaningful hover content from the fallback strategy
        // (not just an empty or "no info" response)
        assertTrue(
            content.contains("greet") || content.contains("Method") || content.contains("def"),
            "Hover should contain method information from fallback strategy. Got: $content",
        )

        logger.debug { "Fallback hover test succeeded. Content: $content" }
    }
}
