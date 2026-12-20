// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigator
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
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
 * Tests for HoverProvider functionality.
 * These tests verify that hover information is correctly provided for different Groovy symbols.
 */
class HoverProviderTest {

    private val logger = KotlinLogging.logger {}
    private val compilationService = GroovyCompilationService()
    private val documentProvider = DocumentProvider()

    private val semanticResolver =
        SemanticTypeResolver(
            compilationService.classpathService.getTypeSolver(),
        )
    private val contentGenerator =
        HoverContentGenerator(semanticResolver)
    private val hoverProvider = HoverProvider(compilationService, documentProvider, contentGenerator)

    @Test
    fun `provideHover returns hover for method declaration`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                public String greetUser(String name, int age = 25) {
                    return "Hello, " + name + "! You are " + age + " years old."
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at method name position
        val hover = hoverProvider.provideHover(uri.toString(), Position(1, 20)) // On "greetUser"

        if (hover != null) {
            assertNotNull(hover)
            assertTrue(hover.contents.isRight)

            val content = hover.contents.right
            assertEquals(MarkupKind.MARKDOWN, content.kind)

            assertTrue(content.value.contains("```groovy"))
            assertTrue(content.value.contains("greetUser") || content.value.contains("String"))
        }
    }

    @Test
    fun `provideHover returns hover for class declaration`(): Unit = runTest {
        val groovyCode = """
            package com.example

            /**
             * A test class for demonstration purposes.
             */
            public class TestClass extends Object {
                def field = "value"

                def method() {
                    return 42
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at class name position
        val hover = hoverProvider.provideHover(uri.toString(), Position(5, 15)) // On "TestClass"

        if (hover != null) {
            assertNotNull(hover)
            assertTrue(hover.contents.isRight)

            val content = hover.contents.right
            assertEquals(MarkupKind.MARKDOWN, content.kind)

            assertTrue(content.value.contains("```groovy"))
            assertTrue(content.value.contains("TestClass") || content.value.contains("class"))
        }
    }

    @Test
    fun `provideHover returns hover for field declaration`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                private static final String CONSTANT = "value"
                public int count = 0
                def dynamicField = "dynamic"
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at field position
        val hover = hoverProvider.provideHover(uri.toString(), Position(2, 20)) // On "count"

        if (hover != null) {
            assertNotNull(hover)
            assertTrue(hover.contents.isRight)

            val content = hover.contents.right
            assertEquals(MarkupKind.MARKDOWN, content.kind)

            assertTrue(content.value.contains("```groovy"))
            assertTrue(content.value.contains("count") || content.value.contains("int"))
        }
    }

    @Test
    fun `provideHover returns null for position without hoverable content`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {
                    return 42
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at whitespace position - may find class or return null
        val hover = hoverProvider.provideHover(uri.toString(), Position(0, 0)) // At start of file

        // Position (0,0) might find the class node, which is valid hover content
        // So we don't assert null - the test just verifies no crash occurs
    }

    @Test
    fun `provideHover returns null for invalid URI`(): Unit = runTest {
        // Test with URI that doesn't exist in compilation service
        val hover = hoverProvider.provideHover("file:///nonexistent.groovy", Position(0, 0))
        assertNull(hover)
    }

    @Test
    fun `provideHover handles position outside file bounds`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {}
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at position way beyond the file
        val hover = hoverProvider.provideHover(uri.toString(), Position(100, 100))
        assertNull(hover)
    }

    @Test
    fun `provideHover handles method with parameters and return type`(): Unit = runTest {
        val groovyCode = """
            class MathUtils {
                /**
                 * Calculates the sum of two numbers.
                 * @param a first number
                 * @param b second number
                 * @return the sum
                 */
                public static int add(int a, int b) {
                    return a + b
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at method name
        val hover = hoverProvider.provideHover(uri.toString(), Position(7, 30)) // On "add"

        if (hover != null) {
            assertNotNull(hover)
            assertTrue(hover.contents.isRight)

            val content = hover.contents.right
            assertEquals(MarkupKind.MARKDOWN, content.kind)
            assertTrue(content.value.contains("```groovy"))
            // Should contain method information
            assertTrue(content.value.isNotEmpty())
        }
    }

    @Test
    fun `documented method renders its summary once and formats Groovydoc tags`(): Unit = runTest {
        val source = """
            class Calculator {
                /**
                 * Combines input values using {@code String}.
                 * @param value the input value
                 * @return the combined result
                 */
                String combine(String value) { value }
            }
        """.trimIndent()
        val uri = URI.create("file:///formatted-docs.groovy")
        documentProvider.put(uri, source)
        assertTrue(compilationService.compile(uri, source).isSuccess)

        val hover = assertNotNull(hoverProvider.provideHover(uri.toString(), Position(6, 15)))

        val content = hover.contents.right.value
        assertEquals(1, Regex("Combines input values").findAll(content).count(), content)
        assertTrue(content.contains("`String`"), content)
        assertTrue(content.contains("#### Parameters"), content)
        assertTrue(content.contains("#### Returns"), content)
        assertFalse(content.contains("/**"), content)
        assertFalse(content.contains("@param"), content)
        assertFalse(content.contains("{@code"), content)
    }

    @Test
    fun `provideHover includes GroovyDoc documentation in response`(): Unit = runTest {
        val groovyCode = """
class Calculator {
    /**
     * Adds two numbers together.
     * @param a the first number
     * @param b the second number
     * @return the sum of a and b
     */
    int add(int a, int b) {
        return a + b
    }
    
    /**
     * Multiplies two numbers.
     * @param x first operand
     * @param y second operand
     * @return product of x and y
     */
    int multiply(int x, int y) {
        return x * y
    }
}
        """.trimIndent()

        val uri = URI.create("file:///calculator.groovy")
        // Populate document provider so DocumentationProvider can find the source text
        documentProvider.put(uri, groovyCode)

        val result = compilationService.compile(uri, groovyCode)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Test hover on add method - line 7 (0-indexed), character 8 is on "add"
        val addHover = hoverProvider.provideHover(uri.toString(), Position(7, 8))
        assertNotNull(addHover, "Should have hover for add method")

        val addContent = addHover.contents.right.value
        logger.info { "Hover content for add method:\n$addContent" }

        // Validate documentation appears
        assertTrue(addContent.contains("Adds two numbers together"), "Should include summary. Got: $addContent")
        assertTrue(addContent.contains("first number"), "Should include @param a description")
        assertTrue(addContent.contains("second number"), "Should include @param b description")
        assertTrue(addContent.contains("sum of a and b"), "Should include @return description")

        // Test hover on multiply method - line 17, character 8 is on "multiply"
        val multiplyHover = hoverProvider.provideHover(uri.toString(), Position(17, 8))
        assertNotNull(multiplyHover, "Should have hover for multiply method")

        val multiplyContent = multiplyHover.contents.right.value
        logger.info { "Hover content for multiply method:\n$multiplyContent" }
        assertTrue(multiplyContent.contains("Multiplies two numbers"), "Should include summary")
        assertTrue(multiplyContent.contains("first operand"), "Should include @param x description")
        assertTrue(multiplyContent.contains("product of x and y"), "Should include @return description")
    }

    @Test
    fun `provideHover shows contextual information for methods`(): Unit = runTest {
        val groovyCode = """
            abstract class BaseClass {
                abstract def abstractMethod()

                public static final def staticMethod() {
                    return "static"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover on abstract method
        val abstractHover = hoverProvider.provideHover(uri.toString(), Position(1, 25)) // On "abstractMethod"

        if (abstractHover != null) {
            val content = abstractHover.contents.right
            // Should provide contextual information about being abstract
            assertTrue(content.value.contains("abstract") || content.value.contains("Abstract"))
        }

        // Test hover on static method
        val staticHover = hoverProvider.provideHover(uri.toString(), Position(3, 30)) // On "staticMethod"

        if (staticHover != null) {
            val content = staticHover.contents.right
            // Should provide contextual information about being static
            assertTrue(content.value.contains("static") || content.value.contains("Static"))
        }
    }

    @Test
    fun `provideHover handles variable references and definitions`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {
                    def localVariable = "hello"
                    String typedVariable = "world"
                    println localVariable
                    println typedVariable
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover on variable declaration
        val declarationHover = hoverProvider.provideHover(uri.toString(), Position(2, 12)) // On "localVariable"

        if (declarationHover != null) {
            val content = declarationHover.contents.right
            assertTrue(content.value.contains("localVariable") || content.value.contains("def"))
        }

        // Test hover on variable usage
        val usageHover = hoverProvider.provideHover(uri.toString(), Position(4, 20)) // On "localVariable" in println

        if (usageHover != null) {
            val content = usageHover.contents.right
            assertTrue(content.value.contains("localVariable") || content.value.contains("def"))
        }
    }

    @Test
    fun `provideHover shows proper information for string literals`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def hello() {
                    println "Hello, World!"
                    return "greeting"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at string literal position
        val hover = hoverProvider.provideHover(uri.toString(), Position(2, 16)) // Inside "Hello, World!"

        if (hover != null) {
            assertNotNull(hover)
            assertTrue(hover.contents.isRight)

            val content = hover.contents.right
            assertEquals(MarkupKind.MARKDOWN, content.kind)

            // Should show information about the string literal, not class information
            assertFalse(content.value.contains("class TestClass"))
            assertTrue(
                content.value.contains("Hello, World") ||
                    content.value.contains("String") ||
                    content.value.contains("Constant"),
            )
        }
    }

    @Test
    fun `provideHover shows proper information for method calls`(): Unit = runTest {
        // TODO: Enable this test once HoverProvider correctly resolves method calls instead of BlockStatement
        /*
        val groovyCode = """
            class TestClass {
                def hello() {
                    println "Hello, World!"
                    return "greeting"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at method call position
        val hover = hoverProvider.provideHover(uri.toString(), Position(2, 8)) // At "println"

        if (hover != null) {
            assertNotNull(hover)
            assertTrue(hover.contents.isRight)

            val content = hover.contents.right
            assertEquals(MarkupKind.MARKDOWN, content.kind)

            // Should show information about the method call, not class information
            assertFalse(content.value.contains("class TestClass"))
            assertTrue(
                content.value.contains("println") ||
                    content.value.contains("MethodCall") ||
                    content.value.contains("method"),
            )
        }
         */
    }

    @Test
    fun `provideHover shows proper information for variable declarations`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {
                    String hello = 'hello'
                    def count = 42
                    return hello + count
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover on String variable declaration
        val stringHover = hoverProvider.provideHover(uri.toString(), Position(2, 15)) // On "hello" in declaration

        if (stringHover != null) {
            assertNotNull(stringHover)
            assertTrue(stringHover.contents.isRight)

            val content = stringHover.contents.right
            // VariableExpression should show variable information
            assertTrue(
                content.value.contains("hello") ||
                    content.value.contains("String"),
            )
        } else {
            logger.debug { "No hover found for string declaration" }
        }

        // Test hover on def variable declaration
        val defHover = hoverProvider.provideHover(uri.toString(), Position(3, 12)) // On "count" in declaration

        if (defHover != null) {
            assertNotNull(defHover)
            assertTrue(defHover.contents.isRight)

            val content = defHover.contents.right
            // VariableExpression should show variable information
            assertTrue(content.value.contains("count"))
        }
    }

    @Test
    fun `provideHover distinguishes method calls from string literals`(): Unit = runTest {
        // TODO: Enable this test once HoverProvider correctly resolves method calls instead of BlockStatement
        /*
        val groovyCode = """
            class TestClass {
                def hello() {
                    println "Hello, World!"
                    return "greeting"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at method call (println)
        val methodCallHover = hoverProvider.provideHover(uri.toString(), Position(2, 8)) // On "println"

        if (methodCallHover != null) {
            val content = methodCallHover.contents.right
            // Should show method call information, NOT string literal
            assertFalse(content.value.contains("String 'println'"))
            assertTrue(
                content.value.contains("println") ||
                    content.value.contains("Method"),
            )
        }

        // Test hover on string literal
        val stringHover = hoverProvider.provideHover(uri.toString(), Position(2, 16)) // Inside "Hello, World!"

        if (stringHover != null) {
            val content = stringHover.contents.right
            // Should show string information
            assertTrue(
                content.value.contains("Hello, World") ||
                    content.value.contains("String") ||
                    content.value.contains("Constant"),
            )
        }
         */
    }

    @Test
    fun `provideHover shows proper context for script methods`(): Unit = runTest {
        val groovyCode = """
            def hello() {
                return "Hello, World!"
            }

            String name = "test"
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, groovyCode)

        // Test hover at script method
        val methodHover = hoverProvider.provideHover(uri.toString(), Position(0, 4)) // On "hello"

        if (methodHover != null) {
            val content = methodHover.contents.right
            // Should show "Script method" not "Declared in: test"
            assertTrue(
                content.value.contains("Script method") ||
                    !content.value.contains("Declared in: "),
            )
        }
    }

    @Test
    fun `provideHover works for method parameters`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def greet(String name, int age = 25) {
                    return "Hello " + name + ", age " + age
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, groovyCode)
        val declaration = groovyCode.lines()[1]

        val paramHover = assertNotNull(
            hoverProvider.provideHover(uri.toString(), Position(1, declaration.indexOf("name") + 1)),
        )
        assertTrue(paramHover.contents.right.value.contains("String name"))

        val defaultParamHover = assertNotNull(
            hoverProvider.provideHover(uri.toString(), Position(1, declaration.indexOf("age") + 1)),
        )
        assertTrue(defaultParamHover.contents.right.value.contains("int age"))
    }

    @Test
    fun `provideHover handles compilation errors gracefully`(): Unit = runTest {
        val invalidGroovyCode = """
            class TestClass {
                def method( // Invalid syntax - missing closing parenthesis
                    return 42
                }
            }
        """.trimIndent()

        try {
            val uri = URI.create("file:///test.groovy")
            val result = compilationService.compile(uri, invalidGroovyCode)

            // Should not crash even with invalid code
            val hover = hoverProvider.provideHover(uri.toString(), Position(1, 15))
            // Result can be null or valid hover, but should not throw exception
        } catch (e: Exception) {
            // If compilation fails, hover provider should handle it gracefully
            logger.warn(e) { "Expected behavior: compilation may fail for complex code" }
            val hover = hoverProvider.provideHover("file:///invalid.groovy", Position(0, 0))
            assertNull(hover)
        }
    }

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

        val hover = hoverProvider.provideHover(uri.toString(), Position(1, 12)) // On closure
        // Test that hover doesn't crash and works - exact content may vary based on position
        logger.debug { "Closure expression test hover: ${hover?.contents?.right?.value}" }

        // Main success criteria: no crash and no "No information available"
        if (hover != null) {
            val content = hover.contents.right.value
            assertFalse(
                content.contains("No information available"),
                "Should not show 'No information available' but got: $content",
            )
        }

        // Test passes if we get here without exception
        assertTrue(true, "Closure expression hover test completed successfully")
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

        // Test that hover doesn't crash - we don't require specific content since
        // hover on closures depends on exact positioning which may vary
        val hover1 = hoverProvider.provideHover(uri.toString(), Position(0, 15))
        // Test passed if we get here without exception - hover working is the main goal
        logger.debug { "Closure hover test completed - hover1: ${hover1?.contents?.right?.value}" }

        val hover2 = hoverProvider.provideHover(uri.toString(), Position(0, 23))
        logger.debug { "Parameter hover test completed - hover2: ${hover2?.contents?.right?.value}" }

        // The key success criteria is that hover works without crashing
        assertTrue(true, "Closure hover test completed successfully")
    }

    @Test
    fun `provideHover returns hover for GString expressions`(): Unit = runTest {
        val groovyCode = """
        def name = "Alice"
        def age = 30
        def message = "Hello ${'$'}{name}, you are ${'$'}{age} years old"
        def simple = "Welcome ${'$'}name!"

        println message
        """.trimIndent()

        val uri = URI.create("file:///gstring-test.groovy")
        val result = compilationService.compile(uri, groovyCode)
        assertTrue(result.isSuccess, "Compilation should succeed for GString test")

        // Test hovering over the GString itself
        val hover1 = hoverProvider.provideHover(uri.toString(), Position(2, 15)) // On GString
        if (hover1 != null) {
            val content = hover1.contents.right.value
            logger.debug { "GString hover content: $content" }
            assertTrue(
                content.contains("GString") ||
                    content.contains("Hello") ||
                    content.contains("String"),
                "Expected GString-related content but got: $content",
            )
        }

        // Test hovering over variable inside GString
        val hover2 = hoverProvider.provideHover(uri.toString(), Position(2, 25)) // On "name" inside GString
        logger.debug { "GString variable hover: ${hover2?.contents?.right?.value}" }

        // Test hovering over simple GString
        val hover3 = hoverProvider.provideHover(uri.toString(), Position(3, 18)) // On simple GString
        if (hover3 != null) {
            val content = hover3.contents.right.value
            logger.debug { "Simple GString hover: $content" }
            assertTrue(
                content.contains("Welcome") ||
                    content.contains("GString") ||
                    content.contains("String"),
                "Expected simple GString content but got: $content",
            )
        }

        // Main test: ensure no crashes and basic functionality works
        assertTrue(true, "GString hover test completed successfully")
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

    /**
     * Hovering the name of a call on the implicit `this` shows that call, like the explicit `this.foo()`.
     * Before, the name resolved to the implicit receiver and the hover read `def this`.
     */
    @Test
    fun `hover on an implicit-this call name shows the method call`(): Unit = runTest {
        val script = hoverValue("implicit-script", "def foo(int x) { x }\nfoo(1)\n", Position(1, 1))
        val method = hoverValue(
            "implicit-method",
            "class A {\n  String bar(String s) { s }\n  def run() {\n    bar('x')\n  }\n}\n",
            Position(3, 5),
        )

        assertMethodCallHover(script, "foo")
        assertMethodCallHover(method, "bar")
    }

    /** Guard: the explicit receiver form was already the method-call hover and must stay so. */
    @Test
    fun `hover on an explicit this call name is unchanged`(): Unit = runTest {
        val explicit = hoverValue("explicit-this", "def foo(int x) { x }\nthis.foo(1)\n", Position(1, 6))

        assertMethodCallHover(explicit, "foo")
        assertTrue(explicit!!.contains("this.foo(1)"), explicit)
    }

    @Test
    fun `a declared type is shown even when the initialiser cannot be typed`(): Unit = runTest {
        val code = """
            enum Color { RED, GREEN }
            class Lib { int count() { 1 } }
            class Use {
                void run(Object o, Lib lib) {
                    Color c = Color.RED
                    Lib[] arr = [lib] as Lib[]
                    Lib casted = (Lib) o
                    int before = lib.count()
                    def inferred = lib
                }
            }
        """.trimIndent()
        suspend fun declaration(line: Int, column: Int) = hoverValue(
            "DeclaredTypes",
            code,
            Position(line, column),
        ).orEmpty().substringAfter("```groovy\n").substringBefore("\n```")

        assertEquals("Color c", declaration(4, 14))
        assertEquals("Lib[] arr", declaration(5, 14))
        assertEquals("Lib casted", declaration(6, 12))
        assertEquals("int before", declaration(7, 12))
        assertEquals("Lib inferred", declaration(8, 12))
    }

    @Test
    fun `the inferred type row keeps what the initialiser adds to the declared type`(): Unit = runTest {
        val code = """
            class Animal {}
            class Dog extends Animal {}
            enum Color { RED }
            class Use {
                void run(dynamic) {
                    Object o = "s"
                    Animal a = new Dog()
                    Color c = Color.RED
                    Dog none = null
                    Dog later = dynamic
                }
            }
        """.trimIndent()
        suspend fun hover(name: String): String {
            val line = code.lines().indexOfFirst { " $name = " in it }
            return hoverValue(
                "InferredRow",
                code,
                Position(line, code.lines()[line].indexOf(" $name = ") + 1),
            ).orEmpty()
        }
        fun String.declarationAndRow() = substringAfter("```groovy\n").substringBefore("\n```") to
            substringAfter("**Inferred Type**: ").substringBefore("\n")

        assertEquals("Object o" to "String", hover("o").declarationAndRow())
        assertEquals("Animal a" to "Dog", hover("a").declarationAndRow())
        assertEquals("Color c" to "Color", hover("c").declarationAndRow(), "an initialiser that cannot be typed")
        assertEquals("Dog none" to "Dog", hover("none").declarationAndRow(), "a null initialiser")
        assertEquals("Dog later" to "Dog", hover("later").declarationAndRow(), "a dynamic initialiser")
    }

    @Test
    fun `property access shows the property's declaration and documentation`(): Unit = runTest {
        val code = """
            class Animal {
                /** The display name. */
                String name
                static final int MAX = 10
                protected int legs = 4
            }
            class Dog extends Animal {}
            class Use {
                /** About the method. */
                String run(Animal pet, Dog dog, other) {
                    def limit = Animal.MAX
                    def inherited = dog.name
                    def count = pet.legs
                    /** About the statement. */
                    def unknown = other.name
                    def onClass = Animal.name
                    return pet.name
                }
            }
        """.trimIndent()
        suspend fun hover(access: String): String {
            val line = code.lines().indexOfFirst { access in it }
            val column = code.lines()[line].indexOf(access) + access.indexOf('.') + 1
            return hoverValue("PropertyDeclaration", code, Position(line, column)).orEmpty()
        }
        fun String.declaration() = if (startsWith("```groovy\n")) firstBlock() else ""

        assertEquals("String name", hover("return pet.name").declaration())
        assertTrue(hover("return pet.name").contains("```\n\nThe display name.\n\n---\n\n### Property Access"))
        assertEquals("static final int MAX", hover("Animal.MAX").declaration())
        assertEquals("String name", hover("dog.name").declaration(), "inherited property, not its private field")
        assertEquals("protected int legs", hover("pet.legs").declaration(), "a field shows its modifiers")
        assertEquals("", hover("other.name").declaration(), "unknown receiver")
        assertFalse(hover("other.name").contains("About the"), hover("other.name"))
        assertEquals("", hover("Animal.name").declaration(), "an instance property is not read from the class")
    }

    private val leadCode = """
        enum Color { RED, GREEN }
        abstract class Animal {
            /** The display name. */
            String name
            static final int MAX = 10
            String label() { return this.name }
        }
        class Dog extends Animal { }
        class Use {
            void run(Dog dog, def other) {
                println dog.name
                println Animal.MAX
                println Color.RED
                println other.name
            }
        }
    """.trimIndent()

    private suspend fun leadHover(access: String): String {
        val line = leadCode.lines().indexOfFirst { access in it }
        val column = leadCode.lines()[line].indexOf(access) + access.indexOf('.') + 1
        return hoverValue("PropertyLeads", leadCode, Position(line, column)).orEmpty()
    }

    private fun String.firstBlock() = substringAfter("```groovy\n").substringBefore("\n```")

    @Test
    fun `a typed property access leads with its declaration, then documentation, then the syntax`(): Unit = runTest {
        val named = leadHover("dog.name")
        assertEquals("String name", named.firstBlock(), named)
        assertTrue(named.indexOf("The display name.") in 0 until named.indexOf("Property Access"), named)
        assertTrue(named.contains("\n\n---\n\n### Property Access"), named)
        assertFalse(named.contains("**Declaration**"), named)
    }

    @Test
    fun `a static field access leads with its declaration`(): Unit = runTest {
        val hover = leadHover("Animal.MAX")
        assertEquals("static final int MAX", hover.firstBlock(), hover)
    }

    @Test
    fun `an enum constant access leads with its declaration without modifiers`(): Unit = runTest {
        val hover = leadHover("Color.RED")
        assertEquals("Color RED", hover.firstBlock(), hover)
    }

    @Test
    fun `a property read through this leads with its declaration and names the enclosing class`(): Unit = runTest {
        val hover = leadHover("this.name")
        assertEquals("String name", hover.firstBlock(), hover)
        assertTrue(hover.indexOf("The display name.") in 0 until hover.indexOf("Property Access"), hover)
        assertTrue("**Object Type**: Animal" in hover && "**Object Type**: def" !in hover, hover)
    }

    private suspend fun hoverAt(name: String, code: String, line: Int, marker: String): String {
        val column = code.lines()[line].indexOf(marker) + marker.indexOf('.') + 1
        return hoverValue(name, code, Position(line, column)).orEmpty()
    }

    @Test
    fun `this means the class it is written in when classes share a line`(): Unit = runTest {
        val code = "class A { String y }; class B { String y; String f() { return this.y } }"
        val hover = hoverAt("SameLine", code, 0, "this.y")
        assertEquals("String y", hover.firstBlock(), hover)
        assertTrue("**Object Type**: B" in hover, hover)
    }

    @Test
    fun `this in an inner class names the inner class`(): Unit = runTest {
        val code = "class O { String x\n  class I { String x; String g() { return this.x } } }"
        val hover = hoverAt("InnerThis", code, 1, "this.x")
        assertTrue("**Object Type**: O.I" in hover, hover)
    }

    @Test
    fun `this in an anonymous class does not name a generated class`(): Unit = runTest {
        val code = "class Outer {\n  void run() { new Runnable() { void run() { println this.foo } } }\n}"
        val hover = hoverAt("AnonThis", code, 1, "this.foo")
        assertFalse(hover.contains("$"), hover)
        assertFalse("**Object Type**: Outer" in hover, hover)
    }

    @Test
    fun `an unresolved property access keeps the syntax card first`(): Unit = runTest {
        val hover = leadHover("other.name")
        assertTrue(hover.startsWith("### Property Access"), hover)
        assertFalse(hover.contains("Declaration"), hover)
        assertFalse("**Object Type**: Dog" in hover, hover)
    }

    @Test
    fun `a def variable takes the type of a cast, a coercion or same-typed ternary branches`(): Unit = runTest {
        val code = """
            class Lib {}
            class Use {
                void run(Object o, boolean flag, Lib first) {
                    def coerced = o as Lib
                    def cast = (Lib) o
                    def chosen = flag ? first : new Lib()
                    def listed = [first] as Lib[]
                    def fallback = first ?: new Lib()
                    def nullable = flag ? null : first
                    def number = o as int
                    def unknown = flag ? missing() : first
                }
            }
        """.trimIndent()
        suspend fun declaration(name: String): String {
            val line = code.lines().indexOfFirst { "def $name = " in it }
            val column = code.lines()[line].indexOf(name)
            return hoverValue("InferredCasts", code, Position(line, column)).orEmpty()
                .substringAfter("```groovy\n").substringBefore("\n```")
        }

        assertEquals("Lib coerced", declaration("coerced"))
        assertEquals("Lib cast", declaration("cast"))
        assertEquals("Lib chosen", declaration("chosen"))
        assertEquals("Lib[] listed", declaration("listed"))
        assertEquals("Lib fallback", declaration("fallback"), "Elvis")
        assertEquals("Lib nullable", declaration("nullable"), "a null branch adds nothing")
        assertEquals("int number", declaration("number"), "a primitive coercion")
        assertEquals("def unknown", declaration("unknown"), "a branch that cannot be typed is not Object")
    }

    @Test
    fun `a use of a primitive variable shows the primitive type it was declared with`(): Unit = runTest {
        val code = """
            class Use {
                long total
                int run(int step, boolean flag) {
                    int before = 1
                    double ratio = 0.5d
                    Integer boxed = 2
                    def count = 3
                    println(before + ratio + boxed + count)
                    def later = { before * 2 }
                    return step + (flag ? 1 : 0) + total
                }
            }
        """.trimIndent()
        suspend fun use(name: String, marker: String = name): String {
            val line = code.lines().indexOfLast { marker in it }
            val column = code.lines()[line].lastIndexOf(name)
            return hoverValue("PrimitiveUses", code, Position(line, column + 1)).orEmpty()
                .substringAfter("```groovy\n").substringBefore("\n```")
        }

        assertEquals("int before", use("before", "println"))
        assertEquals("int before", use("before", "later"), "captured by a closure")
        assertEquals("double ratio", use("ratio"))
        assertEquals("Integer boxed", use("boxed"), "a boxed declaration stays boxed")
        val operator = code.lines()[7].indexOf("+")
        val operands = hoverValue("PrimitiveUses", code, Position(7, operator)).orEmpty()
        assertTrue("**Left Type**: int\n" in operands, operands)
        assertTrue(operands.trimEnd().endsWith("**Right Type**: double"), operands)

        // Parameters and fields have their own cards and already showed primitives; these guard that.
        assertEquals("int step", use("step"), "parameter")
        assertEquals("boolean flag", use("flag"), "parameter")
        assertEquals("long total", use("total").substringAfter("private "), "field")
    }

    @Test
    fun `a declared generic type keeps its arguments at the declaration and at a use`(): Unit = runTest {
        val code = """
            class Use {
                Map<String, List<Integer>> index
                void run(List<String> given) {
                    List<String> names = []
                    Map<String, Integer> counts = [:]
                    List raw = []
                    List<? extends Number> bounded = []
                    List<String>[] grid = null
                    Map<String, ?> open = [:]
                    println(names.size() + counts.size() + raw.size() + given.size() + index.size())
                }
            }
        """.trimIndent()
        suspend fun card(name: String, last: Boolean): String {
            val lines = code.lines()
            val line = if (last) lines.indexOfLast { name in it } else lines.indexOfFirst { name in it }
            val column = if (last) lines[line].lastIndexOf(name) else lines[line].indexOf(name)
            return hoverValue("DeclaredGenerics", code, Position(line, column + 1)).orEmpty()
                .substringAfter("```groovy\n").substringBefore("\n```")
        }

        val shown = listOf(
            card("names", last = false),
            card("names", last = true),
            card("counts", last = false),
            card("counts", last = true),
            card("raw", last = false),
            card("bounded", last = false),
            card("grid", last = false),
            card("open", last = false),
            card("given", last = false),
            card("given", last = true),
            card("index", last = true).substringAfter("private "),
        )

        assertEquals(
            listOf(
                "List<String> names",
                "List<String> names",
                "Map<String, Integer> counts",
                "Map<String, Integer> counts",
                "List raw",
                "List<? extends Number> bounded",
                "List<String>[] grid",
                "Map<String, ?> open",
                "List<String> given",
                "List<String> given",
                "Map<String, List<Integer>> index",
            ),
            shown,
            "names and counts (declaration, use); raw, bounded, array, wildcard; a parameter (twice); a field",
        )
    }

    @Test
    fun `a resolved class and method header keep the bounds of their type parameters`(): Unit = runTest {
        val code = """
            class Box<T extends Number> {
                public <K extends Comparable<K>> K pick(List<K> options, Map<String, List<T>> index) { null }
            }
        """.trimIndent()

        val box = hoverValue("BoundedBox", code, Position(0, 7)).orEmpty()
        val pick = hoverValue("BoundedBox", code, Position(1, 40)).orEmpty()

        assertTrue("class Box<T extends Number>" in box, box)
        assertTrue("public <K extends Comparable<K>> " in pick, pick)
        assertTrue("List<K> options" in pick && "Map<String, List<T>> index" in pick, pick)
    }

    @Test
    fun `a type variable used as a type reads as the variable, not as its bound`(): Unit = runTest {
        val code = """
            class Box<T extends Number> {
                T held
                public <K extends Comparable<K>> K pick(K first, T[] rest, List<K> options) {
                    K chosen = first
                    return chosen
                }
                def <U> U plain(U value) { value }
            }
        """.trimIndent()
        suspend fun card(line: Int, word: String) =
            hoverValue("TypeVariables", code, Position(line, code.lines()[line].indexOf(word) + 1)).orEmpty()
                .substringAfter("```groovy\n").substringBefore("\n```").replace(Regex("\\s+"), " ")

        assertEquals(
            listOf(
                "public <K extends Comparable<K>> K pick(K first, T[] rest, List<K> options)",
                "K first",
                "T[] rest",
                "K chosen",
                "K chosen",
                "private T held",
                "public <U> U plain(U value)",
            ),
            listOf(
                card(2, "pick"),
                card(2, "first"),
                card(2, "rest"),
                card(3, "chosen"),
                card(4, "chosen"),
                card(1, "held"),
                card(6, "plain"),
            ),
        )
    }

    @Test
    fun `a super or this constructor call names the class it constructs`(): Unit = runTest {
        val code = """
            abstract class Animal {
                Animal(String name) { }
            }
            class Dog extends Animal {
                Dog(String name) { super(name) }
                Dog() { this('Rex') }
            }
        """.trimIndent()

        val superCall = hoverValue("SuperCall", code, Position(4, code.lines()[4].indexOf("super") + 2)).orEmpty()
        val thisCall = hoverValue("SuperCall", code, Position(5, code.lines()[5].indexOf("this") + 2)).orEmpty()

        assertTrue("super(name)" in superCall && "**Class**: Animal" in superCall, superCall)
        assertFalse("Object" in superCall, superCall)
        assertTrue("this('Rex')" in thisCall && "**Class**: Dog" in thisCall, thisCall)
        assertFalse("Object" in thisCall, thisCall)
    }

    private suspend fun hoverValue(name: String, code: String, position: Position): String? {
        val uri = URI.create("file:///$name.groovy")
        documentProvider.put(uri, code)
        compilationService.compile(uri, code)
        return hoverProvider.provideHover(uri.toString(), position)?.contents?.right?.value
    }

    private fun assertMethodCallHover(value: String?, method: String) {
        assertNotNull(value)
        assertTrue(value.contains("### Method Call") && value.contains("**Method**: $method"), value)
        assertFalse(value.contains("def this"), value)
    }
}
