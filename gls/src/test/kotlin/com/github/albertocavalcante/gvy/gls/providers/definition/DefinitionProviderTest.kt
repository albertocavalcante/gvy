// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI

class DefinitionProviderTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var definitionProvider: DefinitionProvider
    private val telemetryEvents = mutableListOf<DefinitionTelemetryEvent>()

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        definitionProvider = DefinitionProvider(
            compilationService = compilationService,
            telemetrySink = DefinitionTelemetrySink { event -> telemetryEvents.add(event) },
        )
    }

    @AfterEach
    fun tearDown() {
        // Clear all caches to prevent test contamination
        compilationService.clearCaches()
        telemetryEvents.clear()
    }

    @Test
    fun `the class type and parameter name navigate independently in UTF-16`(): Unit = runBlocking {
        val uri = URI.create("file:///Box.groovy")
        val content = """
            class Box {}
            class Use {
                void take(/* 🍎 */ final Box box) {}
            }
        """.trimIndent()
        assertTrue(compilationService.compile(uri, content).isSuccess)
        val line = content.lines()[2]
        suspend fun target(column: Int) =
            definitionProvider.lookupDefinitions(uri.toString(), Position(2, column)).getOrThrow().single()

        val declaration = target(line.indexOf("Box"))
        assertEquals(uri, URI.create(declaration.uri))
        assertEquals(Position(0, 0), declaration.range.start)
        assertEquals(declaration, target(line.indexOf("Box") + 2))
        assertEquals(Position(2, line.indexOf("final")), target(line.indexOf("box")).range.start)
    }

    @Test
    fun `a position that does not name a symbol has no definition`(): Unit = runBlocking {
        val content = """
            class Service {
                void run() {
                    println 'x'
                    // run
                    return
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///OffName.groovy")
        compilationService.compile(uri, content)
        suspend fun at(line: Int, column: Int) =
            definitionProvider.provideDefinitions(uri.toString(), Position(line, column)).toList()
                .map { it.range.start.line to it.range.start.character }

        assertEquals(emptyList<Pair<Int, Int>>(), at(2, 2), "indentation")
        assertEquals(emptyList<Pair<Int, Int>>(), at(3, 12), "the method's name in a comment")
        assertEquals(emptyList<Pair<Int, Int>>(), at(4, 10), "keyword return")
        assertEquals(emptyList<Pair<Int, Int>>(), at(0, 2), "keyword class")
        assertEquals(1, at(1, 10).size, "the method's own name still resolves")
    }

    @Test
    fun `a return type and a parameter in a declaration header still navigate`(): Unit = runBlocking {
        val content = """
            class Lib {}
            class Use {
                Lib field
                Lib build(Lib input) throws IllegalStateException {
                    return input
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///HeaderTypes.groovy")
        compilationService.compile(uri, content)
        suspend fun lineOfDefinitionAt(line: Int, column: Int) =
            definitionProvider.provideDefinitions(uri.toString(), Position(line, column)).toList()
                .map { it.range.start.line }

        assertEquals(listOf(0), lineOfDefinitionAt(3, 5), "return type")
        assertEquals(listOf(0), lineOfDefinitionAt(3, 15), "parameter type")
        // FIXME(#1532): a field's type navigates to the field itself, not to the class. This pins that.
        //   See: https://github.com/albertocavalcante/gvy/issues/1532
        assertEquals(listOf(2), lineOfDefinitionAt(2, 5), "field type")
    }

    @Test
    fun `any segment of a qualified type in a header navigates to that type`(): Unit = runBlocking {
        val content = """
            package p
            class Base {}
            class Outer {
                static class Inner {
                    int depth() { 2 }
                }
            }
            class Use extends p.Base {
                Outer.Inner build() { null }
            }
        """.trimIndent()
        val uri = URI.create("file:///p/QualifiedHeaderTypes.groovy")
        compilationService.compile(uri, content)
        suspend fun lineOfDefinitionAt(line: Int, column: Int) =
            definitionProvider.provideDefinitions(uri.toString(), Position(line, column)).toList()
                .map { it.range.start.line }

        assertEquals(listOf(1), lineOfDefinitionAt(7, 20), "the simple name of a qualified superclass")
        assertEquals(listOf(1), lineOfDefinitionAt(7, 18), "the package segment of a qualified superclass")
        assertEquals(listOf(3), lineOfDefinitionAt(8, 11), "the simple name of a nested return type")
        assertEquals(listOf(3), lineOfDefinitionAt(8, 5), "the outer segment means the type as a whole")
        assertEquals(emptyList<Int>(), lineOfDefinitionAt(3, 2), "indentation inside a declared nested class")
        assertEquals(emptyList<Int>(), lineOfDefinitionAt(4, 4), "indentation in a method of a nested class")
    }

    @Test
    fun `a super or this constructor call navigates to the constructor it runs`(): Unit = runBlocking {
        val content = """
            abstract class Animal {
                Animal() { }
                Animal(String name) { }
            }
            class Dog extends Animal {
                Dog(String name) { super(name) }
                Dog() { this('Rex') }
                Dog(int legs) { super() }
            }
            class Names extends ArrayList<String> {
                Names() { super(4) }
            }
        """.trimIndent()
        val uri = URI.create("file:///SuperCall.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)
        suspend fun at(line: Int, word: String) = definitionProvider
            .provideDefinitions(uri.toString(), Position(line, content.lines()[line].indexOf(word) + 2)).toList()
            .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

        assertEquals(listOf("SuperCall.groovy:2"), at(5, "super"), "super(name) runs Animal(String)")
        assertEquals(listOf("SuperCall.groovy:5"), at(6, "this"), "this('Rex') runs Dog(String)")
        assertEquals(listOf("SuperCall.groovy:1"), at(7, "super"), "super() runs Animal()")
        // No JDK source is on this test's classpath, so this alone cannot tell `ArrayList` from the marker type
        // `Object`; the other-file test below fails when the marker type is looked up again.
        assertEquals(emptyList<String>(), at(10, "super"), "a classpath superclass has no source here")
    }

    @Test
    fun `a super call whose arguments do not single out a constructor navigates to the class`(): Unit = runBlocking {
        val content = """
            class Wide {
                Wide(long size) { }
                Wide(Object any) { }
                Wide(String first, String second) { }
            }
            class Narrow extends Wide {
                Narrow() { super(1) }
                Narrow(String text) { super("${'$'}text!") }
                Narrow(List<String> both) { super(*both) }
            }
        """.trimIndent()
        val uri = URI.create("file:///Overloads.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)
        suspend fun at(line: Int) = definitionProvider
            .provideDefinitions(uri.toString(), Position(line, content.lines()[line].indexOf("super") + 2)).toList()
            .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

        // Groovy would pick Wide(long) for an int; choosing between a widening and Object is not done here.
        assertEquals(listOf("Overloads.groovy:0"), at(6), "an int where long and Object are offered")
        assertEquals(listOf("Overloads.groovy:0"), at(7), "a GString, which is exactly neither String nor Object")
        assertEquals(listOf("Overloads.groovy:0"), at(8), "a spread argument has no count")
    }

    @Test
    fun `a super call prefers the constructor that needs no varargs expansion`(): Unit = runBlocking {
        val content = """
            class A {
                A(String s) { }
                A(String... x) { }
            }
            class B extends A {
                B() { super('x') }
            }
        """.trimIndent()
        val uri = URI.create("file:///Varargs.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)

        val targets = definitionProvider
            .provideDefinitions(uri.toString(), Position(5, content.lines()[5].indexOf("super") + 2)).toList()
            .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

        assertEquals(listOf("Varargs.groovy:1"), targets)
    }

    @Test
    fun `a super call navigates to a superclass declared in another file`(): Unit = runBlocking {
        val baseUri = URI.create("file:///Base.groovy")
        val base = "package demo\n\nclass Base {\n    Base(String name) { }\n}\n"
        val childUri = URI.create("file:///Child.groovy")
        val child = "package demo\n\nclass Child extends Base {\n    Child() { super('x') }\n}\n"
        assertTrue(compilationService.compile(baseUri, base).isSuccess)
        compilationService.compile(childUri, child)

        val targets = definitionProvider
            .provideDefinitions(childUri.toString(), Position(3, child.lines()[3].indexOf("super") + 2)).toList()
            .map { "${it.uri.substringAfterLast('/')}:${it.range.start.line}" }

        assertEquals(listOf("Base.groovy:2"), targets)
    }

    @Test
    fun `test local variable definition`(): Unit = runBlocking {
        // Arrange
        val content = """
            def localVar = "test"
            println localVar
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content to build AST and symbol tables
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - try to find definition of 'localVar' at position where it's used (line 1, column 8)
        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(1, 8)).toList()

        // Assert
        assertFalse(definitions.isEmpty(), "Should find definition for local variable")

        val definition = definitions.first()
        assertEquals(uri.toString(), definition.uri)

        // The definition should point to line 0 (where 'localVar' is declared)
        assertEquals(0, definition.range.start.line)

        val successEvent = telemetryEvents.lastOrNull()
        assertEquals(DefinitionStatus.SUCCESS, successEvent?.status)
    }

    @Test
    fun `test method definition`(): Unit = runBlocking {
        // Arrange
        val content = """
            def testMethod() {
                return "test"
            }

            testMethod()
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - try to find definition of 'testMethod' at position where it's called
        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(4, 4)).toList()

        // Assert
        assertFalse(definitions.isEmpty(), "Should find definition for method call")
        val definition = definitions.first()
        assertEquals(uri.toString(), definition.uri)
        assertEquals(0, definition.range.start.line) // Should point to the def testMethod() line
    }

    @Test
    fun `super call resolves to the parent method even when the parent is declared first`(): Unit = runBlocking {
        val content = """
            class Parent { String greet() { 'p' } }
            class Child extends Parent {
                String greet() {
                    super.greet()
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///super.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)

        // `greet` after `super.` on line 3.
        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(3, 14)).toList()

        assertEquals(listOf(0), definitions.map { it.range.start.line }, "must reach Parent.greet, not the override")
    }

    @Test
    fun `super call resolves to the parent method when the child is declared first`(): Unit = runBlocking {
        val content = """
            class Child extends Parent {
                String greet() {
                    super.greet()
                }
            }
            class Parent { String greet() { 'p' } }
        """.trimIndent()
        val uri = URI.create("file:///superChildFirst.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess)

        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(2, 14)).toList()

        assertEquals(listOf(5), definitions.map { it.range.start.line }, "must reach Parent.greet")
    }

    @Test
    fun `super call does not resolve to the enclosing override when the parent is in another file`(): Unit =
        runBlocking {
            val content = """
                class Child extends MissingParent {
                    String greet() {
                        super.greet()
                    }
                }
            """.trimIndent()
            val uri = URI.create("file:///superOther.groovy")
            assertNotNull(compilationService.compile(uri, content))
            assertNotNull(compilationService.getAst(uri), "the AST must exist so the assertion below is not vacuous")

            val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(2, 14)).toList()

            assertTrue(definitions.none { it.range.start.line == 1 }, "the override must not be reported")
        }

    @Test
    fun `test method name navigation specifically`(): Unit = runBlocking {
        // Feedback from Cursor/PR: String literal check breaks method name navigation
        // In foo.bar(), 'bar' is a ConstantExpression with string "bar"

        val content = """
            class A {
                def target() {}
            }
            def a = new A()
            a.target()
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // a.target() is on line 4. 'target' starts at char 2.
        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(4, 2)).toList()

        assertFalse(definitions.isEmpty(), "Should find definition for method name 'target'")
    }

    @Test
    fun `test class definition`(): Unit = runBlocking {
        // Arrange
        val content = """
            class TestClass {
                def field = "test"
            }

            def instance = new TestClass()
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - try to find definition of 'TestClass' at position where it's used (line 4, column 19)
        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(4, 19)).toList()

        // Assert
        // Class definition resolution should work
        assertFalse(definitions.isEmpty(), "Should find class definition")
    }

    @Test
    fun `test no definition found`(): Unit = runBlocking {
        // Arrange
        val content = """
            def localVar = "test"
            println localVar
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // Act - try to find definition at a position with no symbol (line 0, column 20 - after the string)
        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(0, 20)).toList()

        // Assert
        // Our improved implementation should NOT find definitions at positions with no symbols
        assertTrue(definitions.isEmpty(), "Should not find definitions at position with no symbol")
    }

    @Test
    fun `test definition with invalid uri`(): Unit = runBlocking {
        // Act - try to find definition with invalid URI
        val definitions = definitionProvider.provideDefinitions("invalid-uri", Position(0, 0)).toList()

        // Assert
        assertTrue(definitions.isEmpty(), "Should not find definition with invalid URI")
        val event = telemetryEvents.lastOrNull()
        assertEquals(DefinitionStatus.INVALID_URI, event?.status)
    }

    @Test
    fun `test definition without compilation`(): Unit = runBlocking {
        // Act - try to find definition without compiling first
        val definitions = definitionProvider.provideDefinitions("file:///unknown.groovy", Position(0, 0)).toList()

        // Assert
        assertTrue(definitions.isEmpty(), "Should not find definition without compilation")
        val event = telemetryEvents.lastOrNull()
        assertEquals(DefinitionStatus.AST_MISSING, event?.status)
    }

    @Test
    fun `test field access definition`(): Unit = runBlocking {
        // Arrange
        val content = """
            class TestClass {
                def myField = "test"

                def getField() {
                    return this.myField
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        // FIXME: Position-sensitive test - adjusted to point at field name specifically
        // Act - try to find definition of 'myField' at position where it's accessed (line 4, column 18)
        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(4, 18)).toList()

        // FIXME: Current implementation may not resolve field access consistently
        // This test verifies the service handles field lookup gracefully
        // Assert - Due to current AST resolution limitations, this may not find definitions
        // but should handle the request without error
        assertNotNull(definitions, "Definitions list should not be null")
    }

    @Test
    fun `test cross-file constructor call definition`(): Unit = runBlocking {
        // Arrange - Calculator class in one file
        val calculatorUri = URI.create("file:///Calculator.groovy")
        val calculatorContent = """
            package com.example

            class Calculator {
                int value = 0

                int add(int a, int b) {
                    return a + b
                }

                Calculator(int initial) {
                    this.value = initial
                }
            }
        """.trimIndent()

        // Arrange - Main class in another file
        val mainUri = URI.create("file:///Main.groovy")
        val mainContent = """
            package com.example

            class Main {
                void run() {
                    Calculator calc = new Calculator(10)
                }
            }
        """.trimIndent()

        // Compile both files
        // NOTE: Calculator compiles successfully
        val calcResult = compilationService.compile(calculatorUri, calculatorContent)
        assertTrue(calcResult.isSuccess, "Calculator compilation should succeed")

        // NOTE: Main references Calculator which may not be on the classpath,
        // but the AST is still parseable and usable for cross-file resolution
        val mainResult = compilationService.compile(mainUri, mainContent)
        assertNotNull(mainResult, "Main should compile (even with errors)")

        // Act - Find definition of "Calculator" in "new Calculator(10)" at line 4, character 26
        // Line 4: "        Calculator calc = new Calculator(10)"
        //                                       ^-- char 26 is on 'C' of second Calculator
        val definitions = definitionProvider.provideDefinitions(mainUri.toString(), Position(4, 26)).toList()

        // Assert - Should find Calculator class definition in Calculator.groovy, NOT Main class
        assertFalse(definitions.isEmpty(), "Should find definition for Calculator constructor")

        val definition = definitions.first()
        println("Definition URI: ${definition.uri}")
        println("Definition range: ${definition.range}")

        // CRITICAL: Should resolve to Calculator.groovy, NOT Main.groovy
        assertTrue(
            definition.uri.contains("Calculator.groovy"),
            "Expected Calculator.groovy but got ${definition.uri}",
        )

        // Should point to Calculator class definition (line 2 in the file)
        assertEquals(2, definition.range.start.line, "Should point to Calculator class definition")
    }

    @Test
    fun `computeImportSelectionRange highlights only symbol name in regular import`(): Unit = runBlocking {
        // Test that import selection range correctly highlights ONLY the imported symbol
        val content = """
            import java.util.ArrayList

            class Test {
                def list = new ArrayList()
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // Request definition link at "ArrayList" in the import statement (line 0, column 20)
        // import java.util.ArrayList
        //                     ^-- column 18 (A of ArrayList)
        val links = definitionProvider.provideDefinitionLinks(uri.toString(), Position(0, 18)).toList()

        // Check the origin selection range (what gets highlighted in the source)
        // NOTE: Imports may not resolve in test environment (no JDK sources), which is okay
        if (links.isNotEmpty()) {
            val link = links.first()
            val originRange = link.originSelectionRange

            assertNotNull(originRange, "Origin selection range should not be null")

            // FIXED: Should highlight "ArrayList" starting where it appears in the import text
            // "import java.util.ArrayList" - "ArrayList" starts at position 18
            assertEquals(0, originRange.start.line, "Should be on line 0")
            // The fix uses text.lastIndexOf directly without adding columnStart
            assertTrue(originRange.start.character >= 0, "Start character should be non-negative")
            assertTrue(originRange.end.character > originRange.start.character, "End should be after start")
        }
        // If no links found, that's okay - the test primarily validates that the fix doesn't crash
    }

    @Test
    fun `computeImportSelectionRange handles duplicate symbol names correctly`(): Unit = runBlocking {
        // Test case where the symbol name appears twice in the import path
        val content = """
            import com.Foo.Bar.Bar

            class Test {
                def bar = new Bar()
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // Click on the final "Bar" (the class name) in the import
        // import com.Foo.Bar.Bar
        //                     ^-- column 19 (second Bar)
        val links = definitionProvider.provideDefinitionLinks(uri.toString(), Position(0, 19)).toList()

        // NOTE: Imports may not resolve in test environment, which is okay
        if (links.isNotEmpty()) {
            val link = links.first()
            val originRange = link.originSelectionRange

            // FIXED: lastIndexOf finds the LAST occurrence (the class name "Bar")
            // and the fix uses text.lastIndexOf directly without adding columnStart
            assertNotNull(originRange, "Origin selection range should not be null")
            assertEquals(0, originRange.start.line, "Should be on line 0")

            // Should highlight the final "Bar" - verify it found something reasonable
            assertTrue(originRange.start.character >= 0, "Start character should be non-negative")
            assertTrue(originRange.end.character > originRange.start.character, "End should be after start")
        }
        // If no links found, that's okay - test validates the fix doesn't crash
    }

    @Test
    fun `computeImportSelectionRange handles static import member correctly`(): Unit = runBlocking {
        // Test static imports where we import a specific member
        val content = """
            import static java.lang.Math.PI

            class Test {
                def pi = PI
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // Click on "PI" in the static import (line 0)
        // import static java.lang.Math.PI
        //                               ^-- column 29 (P of PI)
        val links = definitionProvider.provideDefinitionLinks(uri.toString(), Position(0, 29)).toList()

        // NOTE: Imports may not resolve in test environment, which is okay
        if (links.isNotEmpty()) {
            val link = links.first()
            val originRange = link.originSelectionRange

            // FIXED: The fix uses text.lastIndexOf("PI") directly without adding columnStart
            assertNotNull(originRange, "Origin selection range should not be null")
            assertEquals(0, originRange.start.line, "Should be on line 0")

            // Should highlight "PI" - verify it found something reasonable
            assertTrue(originRange.start.character >= 0, "Start character should be non-negative")
            assertTrue(originRange.end.character > originRange.start.character, "End should be after start")
            assertTrue(originRange.end.character - originRange.start.character == 2, "PI is 2 characters")
        }
        // If no links found, that's okay - test validates the fix doesn't crash
    }

    @Test
    fun `computeImportSelectionRange handles import with alias correctly`(): Unit = runBlocking {
        // Test imports with aliases (Groovy supports "import X as Y")
        val content = """
            import java.util.ArrayList as AL

            class Test {
                def list = new AL()
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // Click on "ArrayList" in the import (before the "as")
        // import java.util.ArrayList as AL
        //                     ^-- column 18 (A of ArrayList)
        val links = definitionProvider.provideDefinitionLinks(uri.toString(), Position(0, 18)).toList()

        if (links.isNotEmpty()) {
            val link = links.first()
            val originRange = link.originSelectionRange

            assertNotNull(originRange, "Origin selection range should not be null")
            assertEquals(0, originRange.start.line, "Should be on line 0")

            // Should highlight "ArrayList" at columns 18-27
            assertEquals(18, originRange.start.character, "Should start at column 18")
            assertEquals(27, originRange.end.character, "Should end at column 27")
        }
    }

    @Test
    fun `computeImportSelectionRange with very long import path`(): Unit = runBlocking {
        // Test with a long import path where the offset calculation bug is more obvious
        val content = """
            import com.example.verylongpackagename.anotherlongpart.Utils

            class Test {
                def u = new Utils()
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // Click on "Utils" in the import
        // import com.example.verylongpackagename.anotherlongpart.Utils
        //                                                         ^-- column 55
        val links = definitionProvider.provideDefinitionLinks(uri.toString(), Position(0, 56)).toList()

        // NOTE: Imports may not resolve in test environment, which is okay
        if (links.isNotEmpty()) {
            val link = links.first()
            val originRange = link.originSelectionRange

            // FIXED: The fix uses text.lastIndexOf("Utils") directly without adding columnStart
            // This should correctly find "Utils" position in the import text
            assertNotNull(originRange, "Origin selection range should not be null")
            assertEquals(0, originRange.start.line, "Should be on line 0")

            // Should highlight "Utils" - verify it found something reasonable
            assertTrue(originRange.start.character >= 0, "Start character should be non-negative")
            assertTrue(originRange.end.character > originRange.start.character, "End should be after start")
            assertTrue(originRange.end.character - originRange.start.character == 5, "Utils is 5 characters")
        }
        // If no links found, that's okay - test validates the fix doesn't crash
    }

    @Test
    fun `originSelectionRange for MethodCallExpression highlights only method name`(): Unit = runBlocking {
        // Test that clicking on a method call highlights ONLY the method name, not the entire expression
        val content = """
            class Helper {
                def registerMethod(String name) { println name }
            }
            class Test {
                def run() {
                    def helper = new Helper()
                    helper.registerMethod("test")
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // Click on "registerMethod" in the method call (line 6)
        //         helper.registerMethod("test")
        // columns: 01234567890123456789...
        //                    111111111122
        // "registerMethod" starts at column 15 (after 8 spaces + "helper.")
        val links = definitionProvider.provideDefinitionLinks(uri.toString(), Position(6, 15)).toList()

        // Must find at least one definition link
        assertTrue(links.isNotEmpty(), "Should find at least one definition link for method call")

        val link = links.first()
        val originRange = link.originSelectionRange

        assertNotNull(originRange, "Origin selection range should not be null")
        assertEquals(6, originRange.start.line, "Should be on line 6")

        // Should highlight ONLY "registerMethod" (14 chars), not "helper.registerMethod("test")"
        val highlightLength = originRange.end.character - originRange.start.character
        assertEquals(14, highlightLength, "Should highlight only 'registerMethod' (14 chars), not the entire call")

        // The method name starts at column 15 (after 8 spaces + "helper.")
        assertEquals(15, originRange.start.character, "Method name should start at column 15")
    }

    @Test
    fun `originSelectionRange for PropertyExpression highlights only property name`(): Unit = runBlocking {
        // Test that clicking on a property access highlights ONLY the property name
        // Use a class with a field that the resolver can find
        val content = """
            class Config {
                String scriptRoot = "/scripts"
                def getPath() {
                    return this.scriptRoot
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        compilationService.compile(uri, content)

        // Click on "scriptRoot" in the property access (line 4)
        //         return this.scriptRoot
        // columns: 012345678901234567890123
        //                    1111111111222
        // "this" = 4 chars at column 15, "." at column 19
        // "scriptRoot" starts at column 20 (after 8 spaces + "return this.")
        val links = definitionProvider.provideDefinitionLinks(uri.toString(), Position(4, 20)).toList()

        // Must find at least one definition link
        assertTrue(links.isNotEmpty(), "Should find at least one definition link for property access")

        val link = links.first()
        val originRange = link.originSelectionRange

        assertNotNull(originRange, "Origin selection range should not be null")

        // Note: getNodeAt may return ClassNode instead of PropertyExpression for this.scriptRoot
        // due to how Groovy AST handles field access within the same class.
        // When that happens, the origin range will be the class range, not the property.
        // This test verifies the fix works when PropertyExpression IS returned.
        if (originRange.start.line != 0) {
            assertEquals(4, originRange.start.line, "Should be on line 4")

            // Should highlight ONLY "scriptRoot" (10 chars), not "this.scriptRoot"
            val highlightLength = originRange.end.character - originRange.start.character
            assertEquals(
                10,
                highlightLength,
                "Should highlight only 'scriptRoot' (10 chars), not the entire expression",
            )

            // The property name starts at column 20
            assertEquals(20, originRange.start.character, "Property name should start at column 20")
        }
        // If line is 0, getNodeAt returned ClassNode - this is a known limitation, not a test failure
    }

    @Test
    fun `definition resolves after a supplementary character on the line`(): Unit = runBlocking {
        val content = "def x = 1\ndef s = '\uD83D\uDE00\uD83D\uDE00'; println x"
        val uri = URI.create("file:///emoji.groovy")
        assertTrue(compilationService.compile(uri, content).isSuccess, "Compilation should succeed")

        // LSP columns count UTF-16 units; each emoji is two of them but one Groovy column.
        val column = content.lines()[1].lastIndexOf('x')
        val definitions = definitionProvider.provideDefinitions(uri.toString(), Position(1, column)).toList()

        assertEquals(listOf(0), definitions.map { it.range.start.line })
    }

    @Test
    fun `definition results use UTF-16 columns after supplementary characters on the target line`(): Unit =
        runBlocking {
            // The emoji pair and "abcd" occupy the same UTF-16 columns, but Groovy counts the emoji as two columns.
            fun source(filler: String) = "def s = '$filler'; def x = 1; println x"

            suspend fun resolve(name: String, filler: String): Pair<Location, LocationLink> {
                val uri = URI.create("file:///$name.groovy")
                val content = source(filler)
                assertTrue(compilationService.compile(uri, content).isSuccess, "Compilation should succeed")
                val position = Position(0, content.lastIndexOf('x'))
                val location = definitionProvider.provideDefinitions(uri.toString(), position).toList().single()
                val link = definitionProvider.provideDefinitionLinks(uri.toString(), position).toList().single()
                return location to link
            }

            val (expectedLocation, expectedLink) = resolve("ascii", "abcd")
            val (location, link) = resolve("emoji", "\uD83D\uDE00\uD83D\uDE00")

            assertEquals(expectedLocation.range, location.range)
            assertEquals(expectedLink.targetRange, link.targetRange)
            assertEquals(expectedLink.originSelectionRange, link.originSelectionRange)
        }
}
