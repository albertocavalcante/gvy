// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.types

import com.github.albertocavalcante.groovyparser.ast.NodeRelationshipTracker
import com.github.albertocavalcante.groovyparser.ast.visitor.RecursiveAstVisitor
import com.github.albertocavalcante.gvy.gls.compilation.CompilationContext
import com.github.albertocavalcante.gvy.gls.converters.toGroovyPosition
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.ClasspathTypeLookup
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import groovy.lang.GroovyClassLoader
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.control.io.StringReaderSource
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Integration tests for Type Definition using pragmatic inline test strings.
 * Follows patterns from rust-analyzer and kotlin-language-server.
 */
class TypeDefinitionIntegrationTest {

    private val logger = KotlinLogging.logger {}
    private lateinit var typeResolver: GroovySemantics

    @BeforeEach
    fun setUp() {
        typeResolver = GroovySemantics(ClasspathTypeLookup.jre())
    }

    @Test
    fun `test variable type definition`(): Unit = runTest {
        val code = """
            class Person {
                String name
            }
            def person = new Person()
            person.name = "test"
                  //^ cursor here
        """.trimIndent()

        // Diagnostic version with enhanced debugging
        val (cleanCode, position) = extractCursorPosition(code, "//^")
        val context = compileGroovy(cleanCode)
        val node = context.astModel.getNodeAt(context.uri, position.toGroovyPosition())

        assertNotNull(node, "Should find AST node at position $position")

        typeResolver.inject(context.moduleNode)
        val type = typeResolver.resolveType(node, context.moduleNode)
        logger.debug { "Resolved type: $type" }

        // For property access like "person.name", we expect to resolve to String type
        assertNotNull(type, "Should resolve to a type")
        assertTrue(type is SemanticType.Known, "Should be Known type")
        assertEquals("java.lang.String", type.fqn)
    }

    @Test
    fun `test primitive types return correct type`(): Unit = runTest {
        val code = """
            int count = 42
            count + 1
           //^ cursor here
        """.trimIndent()

        val (cleanCode, position) = extractCursorPosition(code, "//^")
        val context = compileGroovy(cleanCode)
        val node = context.astModel.getNodeAt(context.uri, position.toGroovyPosition())

        assertNotNull(node, "Should find AST node at position $position")

        typeResolver.inject(context.moduleNode)
        val type = typeResolver.resolveType(node, context.moduleNode)
        logger.debug { "Resolved type: $type" }

        assertTrue(type is SemanticType.Primitive || (type is SemanticType.Known && type.fqn == "java.lang.Integer"))
    }

    @Test
    fun `test field type definition`(): Unit = runTest {
        val code = """
            class Person {
                String name
                      //^ cursor here
                int age
            }
        """.trimIndent()

        val (cleanCode, position) = extractCursorPosition(code, "//^")
        val context = compileGroovy(cleanCode)
        val node = context.astModel.getNodeAt(context.uri, position.toGroovyPosition())

        assertNotNull(node, "Should find AST node at position $position")

        val type = typeResolver.resolveType(node, context.moduleNode)
        logger.debug { "Resolved type: $type" }

        assertTrue(type is SemanticType.Known)
        assertEquals("java.lang.String", type.fqn)
    }

    @Test
    fun `test method return type`(): Unit = runTest {
        val code = """
            class Calculator {
                String getName() {
                      //^ cursor here
                    return "calc"
                }
            }
        """.trimIndent()

        assertTypeDefinition(
            code = code,
            cursorMarker = "//^",
            expectedType = "java.lang.String",
        )
    }

    @Test
    fun `test parameter type`(): Unit = runTest {
        val code = """
            class Service {
                void process(String input) {
                            //^ cursor here
                    logger.debug input
                }
            }
        """.trimIndent()

        assertTypeDefinition(
            code = code,
            cursorMarker = "//^",
            expectedType = "java.lang.String",
        )
    }

    @Test
    fun `test def keyword inference`(): Unit = runTest {
        val code = """
            def message = "Hello"
               //^ cursor here
        """.trimIndent()

        assertTypeDefinition(
            code = code,
            cursorMarker = "//^",
            expectedType = "java.lang.String",
        )
    }

    @Test
    fun `test collection literal inference`(): Unit = runTest {
        val code = """
            def numbers = [1, 2, 3]
               //^ cursor here
        """.trimIndent()

        val (cleanCode, position) = extractCursorPosition(code, "//^")
        val context = compileGroovy(cleanCode)
        val node = context.astModel.getNodeAt(context.uri, position.toGroovyPosition())

        if (node != null) {
            val type = typeResolver.resolveType(node, context.moduleNode)
            assertNotNull(type, "Should resolve collection type")
            assertTrue(type is SemanticType.Known, "Should be Known type")
            assertTrue(
                type.fqn.contains("List") || type.fqn.contains("ArrayList"),
                "Should resolve to List type, got: ${type.fqn}",
            )
        }
    }

    @Test
    fun `test constructor call type definition`(): Unit = runTest {
        val code = """
            class Greeter{
                String message="Hi"
                void greet(){
                    println message
                }
            }

            def greeter = new Greeter()
                             //^ cursor here
        """.trimIndent()

        val (cleanCode, position) = extractCursorPosition(code, "//^")
        val context = compileGroovy(cleanCode)

        val node = context.astModel.getNodeAt(context.uri, position.toGroovyPosition())

        assertNotNull(node, "Should find AST node at position $position")

        typeResolver.inject(context.moduleNode)
        val type = typeResolver.resolveType(node, context.moduleNode)

        assertNotNull(type, "Should resolve constructor call to a type")
        assertTrue(type is SemanticType.Known, "Should be Known type")
        assertEquals("Greeter", type.fqn, "Should resolve to Greeter class")
    }

    // Test helper methods

    /**
     * Main assertion helper for type definition tests.
     */
    @Suppress("UnusedParameter", "FunctionParameterNaming") // TODO: Implement location assertion when ready
    private suspend fun assertTypeDefinition(
        code: String,
        cursorMarker: String = "//^",
        expectedType: String? = null,
        _expectedLocation: String? = null,
    ) {
        val (cleanCode, position) = extractCursorPosition(code, cursorMarker)
        val context = compileGroovy(cleanCode)
        val node = context.astModel.getNodeAt(context.uri, position.toGroovyPosition())

        assertNotNull(node, "Should find AST node at position $position")

        context.moduleNode.let { typeResolver.inject(it) }
        val type = typeResolver.resolveType(node, context.moduleNode)
        expectedType?.let {
            assertNotNull(type, "Should resolve to a type")
            assertTrue(type is SemanticType.Known, "Should be Known type for $it")
            assertEquals(it, type.fqn, "Type name mismatch")
        }
    }

    /**
     * Extract cursor position from test code with marker.
     * The marker format is: "//^ cursor here" where ^ points to the column above.
     */
    private fun extractCursorPosition(code: String, marker: String): Pair<String, Position> {
        val lines = code.lines()
        var markerLine = -1
        var caretColumn = -1

        for (lineIndex in lines.indices) {
            val line = lines[lineIndex]
            val markerIndex = line.indexOf(marker)
            if (markerIndex != -1) {
                markerLine = lineIndex
                // Find the position of "^" within the marker comment
                val caretIndex = line.indexOf("^", markerIndex)
                require(caretIndex != -1) { "Caret character '^' not found in marker comment" }
                caretColumn = caretIndex
                break
            }
        }

        require(markerLine != -1) { "Cursor marker '$marker' not found in code" }

        // The caret points to the line ABOVE the marker line
        val targetLine = markerLine - 1
        require(targetLine >= 0) { "Cursor marker cannot be on the first line (no line above to point to)" }

        // Remove the marker line completely
        val cleanLines = lines.toMutableList()
        cleanLines.removeAt(markerLine)

        val cleanCode = cleanLines.joinToString("\n")
        val position = Position(targetLine, caretColumn)

        return cleanCode to position
    }

    /**
     * Compile Groovy code and return CompilationContext.
     */
    private fun compileGroovy(code: String): CompilationContext {
        val config = CompilerConfiguration()
        val classLoader = GroovyClassLoader()
        val compilationUnit = CompilationUnit(config, null, classLoader)

        val source = StringReaderSource(code, config)
        val sourceUnit = SourceUnit("test.groovy", source, config, classLoader, compilationUnit.errorCollector)
        compilationUnit.addSource(sourceUnit)

        val tracker = NodeRelationshipTracker()
        val astModel = RecursiveAstVisitor(tracker)
        val uri = URI.create("file:///test.groovy")

        try {
            // Compile to get AST
            compilationUnit.compile(Phases.CANONICALIZATION)

            // Get the module and visit with our AST visitor
            val module = sourceUnit.ast
            astModel.visitModule(module, uri)

            return CompilationContext(
                uri = uri,
                moduleNode = module,
                astModel = astModel,
                workspaceRoot = null,
            )
        } catch (e: Exception) {
            // Log the compilation error but continue with partial AST
            logger.warn(e) { "Compilation error, proceeding with partial AST: ${e.message}" }
            // Even with compilation errors, we might have partial AST
            val module = sourceUnit.ast ?: ModuleNode(sourceUnit)
            astModel.visitModule(module, uri)

            return CompilationContext(
                uri = uri,
                moduleNode = module,
                astModel = astModel,
                workspaceRoot = null,
            )
        }
    }
}
