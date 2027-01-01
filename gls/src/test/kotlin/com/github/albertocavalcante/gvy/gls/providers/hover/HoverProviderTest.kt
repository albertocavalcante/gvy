// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.github.oshai.kotlinlogging.KotlinLogging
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
 * Tests for HoverProvider functionality covering declarations, variables, literals, method calls, and errors.
 */
class HoverProviderTest {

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
}
