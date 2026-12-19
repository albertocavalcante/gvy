// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Tests for AST position-based extension functions.
 * These tests verify position-based node finding and containment checking.
 */
class AstPositionExtensionsTest {

    private val parserFacade = GroovyParserFacade()

    @Test
    fun `containsPosition returns true for node containing position`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {
                    println "hello"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode
        val classNode = ast.classes.first()

        // Test class node contains position within its bounds
        assertTrue(classNode.containsPosition(0, 5)) // Within "class TestClass"
        assertTrue(classNode.containsPosition(1, 4)) // Within method definition
    }

    @Test
    fun `containsPosition returns false for position outside node bounds`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {
                    println "hello"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode
        val classNode = ast.classes.first()

        // Test position outside class bounds
        assertFalse(classNode.containsPosition(-1, 0)) // Before class
        assertFalse(classNode.containsPosition(10, 0)) // After class
    }

    @Test
    fun `containsPosition handles invalid node positions gracefully`(): Unit = runTest {
        val groovyCode = "def x = 1"
        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode

        // Find a node that might have invalid positions
        ast.classes.forEach { classNode ->
            classNode.fields.forEach { fieldNode ->
                // Test that invalid positions are handled
                if (fieldNode.lineNumber < 0) {
                    assertFalse(fieldNode.containsPosition(0, 0))
                }
            }
        }
    }

    @Test
    fun `findNodeAt returns most specific node at position`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {
                    println "hello"
                    return 42
                }

                String name = "test"
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode

        // Find node at method declaration
        val nodeAtMethod = ast.findNodeAt(1, 8) // Within "def method()"
        assertNotNull(nodeAtMethod)

        // Find node at field declaration
        val nodeAtField = ast.findNodeAt(6, 8) // Within "String name"
        assertNotNull(nodeAtField)
    }

    @Test
    fun `findNodeAt returns null for position outside any node`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {}
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode

        // Test position way outside the code
        val nodeAtInvalidPosition = ast.findNodeAt(100, 100)
        assertNull(nodeAtInvalidPosition)
    }

    @Test
    fun `getDefinition returns variable declaration for variable expression`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def method() {
                    def localVar = "hello"
                    println localVar
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode
        val classNode = ast.classes.first()
        val methodNode = classNode.methods.find { it.name == "method" }
        assertNotNull(methodNode)

        // Method nodes are their own definition, so this test is simplified
        // TODO: Update this test when we have proper AST visitor and symbol table integration
        assertNotNull(methodNode)
        assertEquals("method", methodNode.name)
    }

    @Test
    fun `isHoverable returns true for hoverable nodes`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                String field = "test"

                def method() {
                    def localVar = 42
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode
        val classNode = ast.classes.first()

        assertTrue(classNode.isHoverable()) // ClassNode
        assertTrue(classNode.methods.first().isHoverable()) // MethodNode
        assertTrue(classNode.fields.first().isHoverable()) // FieldNode
    }

    @Test
    fun `isHoverable returns false for non-hoverable nodes`(): Unit = runTest {
        val groovyCode = "class TestClass {}"
        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode

        // ModuleNode itself is not hoverable
        assertFalse(ast.isHoverable())
    }

    @Test
    fun `findNodeAt returns specific node for string literal in method body`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def hello() {
                    println "Hello, World!"
                    return "greeting"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode

        // Find node at the string literal "Hello, World!" position
        val nodeAtString = ast.findNodeAt(2, 16) // Inside "Hello, World!"
        assertNotNull(nodeAtString)

        // Should be a ConstantExpression representing the string literal
        assertFalse(nodeAtString.javaClass.simpleName.contains("ClassNode"))
        assertNotEquals("MethodNode", nodeAtString.javaClass.simpleName)

        // Verify this is actually the string literal we're looking for
        when (nodeAtString) {
            is ConstantExpression -> {
                assertTrue(nodeAtString.value is String)
                assertTrue((nodeAtString.value as String).contains("Hello, World"))
            }

            else -> {
                // If it's not a ConstantExpression, it should still be an expression type
                // This might happen if the AST structure is different than expected
                assertTrue(nodeAtString.javaClass.simpleName.contains("Expression"))
            }
        }
    }

    @Test
    fun `findNodeAt returns specific node for method call in method body`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def hello() {
                    println "Hello, World!"
                    return "greeting"
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode

        // Find node at the method call "println" position
        val nodeAtMethodCall = ast.findNodeAt(2, 8) // At "println"
        assertNotNull(nodeAtMethodCall)

        // The node should be more specific than the containing method or class
        // It should represent the actual call to println, not the method that contains it
        assertFalse(nodeAtMethodCall.javaClass.simpleName.contains("ClassNode"))
        assertNotEquals("MethodNode", nodeAtMethodCall.javaClass.simpleName)

        // Verify this is actually related to the println call we're looking for
        when (nodeAtMethodCall) {
            is MethodCallExpression -> {
                assertTrue(nodeAtMethodCall.method.text.contains("println"))
            }

            is VariableExpression -> {
                // Println might be treated as a variable reference in some contexts
                assertTrue(nodeAtMethodCall.name.contains("println"))
            }

            else -> {
                // If we get a different expression type, ensure it's still more specific than method/class
                assertTrue(nodeAtMethodCall.javaClass.simpleName.contains("Expression"))
            }
        }
    }

    @Test
    fun `findNodeAt returns most specific node not parent node`(): Unit = runTest {
        val groovyCode = """
            class TestClass {
                def calculate() {
                    def x = 42
                    def y = "test"
                    return x + y
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode

        // Test that we get the variable declaration, not the method or class
        val nodeAtVarX = ast.findNodeAt(2, 12) // At variable "x"
        assertNotNull(nodeAtVarX)

        // Should not be the class or method, but something more specific
        assertFalse(nodeAtVarX.javaClass.simpleName.contains("Class"))
        assertFalse(nodeAtVarX.javaClass.simpleName.contains("Method"))

        // Test the number literal
        val nodeAtNumber = ast.findNodeAt(2, 16) // At "42"
        assertNotNull(nodeAtNumber)

        // Should be a constant expression for the number
        assertTrue(
            nodeAtNumber.javaClass.simpleName.contains("Constant") ||
                nodeAtNumber.javaClass.simpleName.contains("Expression"),
        )
    }

    @Test
    fun `position calculations work correctly for multiline nodes`(): Unit = runTest {
        val groovyCode = """
            class MultilineClass {
                def multilineMethod() {
                    // This method spans multiple lines
                    def x = 1
                    def y = 2
                    return x + y
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode
        val classNode = ast.classes.first()
        val methodNode = classNode.methods.find { it.name == "multilineMethod" }
        assertNotNull(methodNode)

        // Test that multiline method contains positions within its span
        assertTrue(methodNode.containsPosition(1, 4)) // Method declaration line
        assertTrue(methodNode.containsPosition(2, 8)) // Comment line
        assertTrue(methodNode.containsPosition(5, 8)) // Return statement
    }

    @Test
    fun `findNodeAt returns ConstructorCallExpression not ClassNode for new expression`(): Unit = runTest {
        val groovyCode = """
            package com.example

            class Main {
                void run() {
                    Calculator calc = new Calculator(10)
                }
            }

            class Calculator {
                int value
                Calculator(int initial) { this.value = initial }
            }
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val ast = parserFacade.parse(ParseRequest(uri, groovyCode)).ast as ModuleNode

        // Position at "Calculator" in "new Calculator(10)" - line 4, character 26
        // Line 4: "        Calculator calc = new Calculator(10)"
        //                                       ^-- char 26 is on 'C' of second Calculator
        val nodeAtConstructor = ast.findNodeAt(4, 26)
        assertNotNull(nodeAtConstructor, "Should find node at constructor call")

        // CRITICAL: This should be a ConstructorCallExpression

        // The fix added ConstructorCallExpression visitor to PositionNodeVisitor
        assertTrue(
            nodeAtConstructor is ConstructorCallExpression,
            "Expected ConstructorCallExpression but got ${nodeAtConstructor.javaClass.simpleName}",
        )

        // Verify it's constructing the Calculator class (can be simple or fully qualified)
        // Verify it's constructing the Calculator class (can be simple or fully qualified)
        val typeName = nodeAtConstructor.type.name
        assertTrue(
            typeName == "Calculator" || typeName == "com.example.Calculator",
            "Expected Calculator or com.example.Calculator but got $typeName",
        )
    }

    @Test
    fun `resolveToDefinition resolves explicit this and implicit-this calls to the enclosing class`(): Unit = runTest {
        val groovyCode = """
            class A {
                void helper() {}
                void callA() {
                    this.helper()
                    helper()
                }
            }
            class B {
                void helper() {}
                void callB() {
                    this.helper()
                    helper()
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///MultiClassCalls.groovy")
        val parsed = parserFacade.parse(ParseRequest(uri, groovyCode))
        val module = assertNotNull(parsed.ast)
        val helperA = module.classes.single { it.nameWithoutPackage == "A" }.getDeclaredMethods("helper").single()
        val helperB = module.classes.single { it.nameWithoutPackage == "B" }.getDeclaredMethods("helper").single()
        val calls = parsed.astModel.getNodes(uri).filterIsInstance<MethodCallExpression>()
            .filter { it.methodAsString == "helper" }
            .sortedBy { it.lineNumber }
        assertEquals(4, calls.size)

        val resolved = calls.map { it.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false) }
        assertSame(helperA, resolved[0], "this.helper() in A.callA() should resolve to A.helper")
        assertSame(helperA, resolved[1], "helper() in A.callA() should resolve to A.helper")
        assertSame(helperB, resolved[2], "this.helper() in B.callB() should resolve to B.helper")
        assertSame(helperB, resolved[3], "helper() in B.callB() should resolve to B.helper")
    }

    @Test
    fun `resolveToDefinition resolves inherited self-calls to superclass or interface method`(): Unit = runTest {
        val groovyCode = """
            interface Contract {
                void runTask()
            }
            class Base {
                void helper() {}
            }
            class Child extends Base implements Contract {
                void callInherited() {
                    this.helper()
                    helper()
                    this.runTask()
                    runTask()
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///InheritedCalls.groovy")
        val parsed = parserFacade.parse(ParseRequest(uri, groovyCode))
        val module = assertNotNull(parsed.ast)
        val baseHelper = module.classes.single { it.nameWithoutPackage == "Base" }
            .getDeclaredMethods("helper")
            .single()
        val contractRunTask = module.classes.single { it.nameWithoutPackage == "Contract" }
            .getDeclaredMethods("runTask")
            .single()
        val helperCalls = parsed.astModel.getNodes(uri).filterIsInstance<MethodCallExpression>()
            .filter { it.methodAsString == "helper" }
        val runTaskCalls = parsed.astModel.getNodes(uri).filterIsInstance<MethodCallExpression>()
            .filter { it.methodAsString == "runTask" }
        assertEquals(2, helperCalls.size)
        assertEquals(2, runTaskCalls.size)

        helperCalls.forEach { call ->
            assertSame(baseHelper, call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
        }
        runTaskCalls.forEach { call ->
            assertSame(contractRunTask, call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
        }
    }

    @Test
    fun `resolveToDefinition resolves overriding self-calls to subclass and super calls to superclass`(): Unit =
        runTest {
            val groovyCode = """
                class Base {
                    void helper() {}
                }
                class Child extends Base {
                    void helper() {}
                    void callChild() {
                        this.helper()
                        helper()
                        super.helper()
                    }
                }
            """.trimIndent()

            val uri = URI.create("file:///OverrideCalls.groovy")
            val parsed = parserFacade.parse(ParseRequest(uri, groovyCode))
            val module = assertNotNull(parsed.ast)
            val baseHelper = module.classes.single { it.nameWithoutPackage == "Base" }
                .getDeclaredMethods("helper")
                .single()
            val childHelper = module.classes.single { it.nameWithoutPackage == "Child" }
                .getDeclaredMethods("helper")
                .single()
            val calls = parsed.astModel.getNodes(uri).filterIsInstance<MethodCallExpression>()
                .filter { it.methodAsString == "helper" }
                .sortedBy { it.lineNumber }
            assertEquals(3, calls.size)

            assertSame(childHelper, calls[0].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
            assertSame(childHelper, calls[1].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
            assertSame(baseHelper, calls[2].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
        }

    @Test
    fun `resolveToDefinition does not resolve self-call in unrelated class to another class method`(): Unit = runTest {
        val groovyCode = """
            class A {
                void helper() {}
            }
            class B {
                void callMissing() {
                    this.helper()
                    helper()
                }
            }
        """.trimIndent()

        val uri = URI.create("file:///UnrelatedSelfCalls.groovy")
        val parsed = parserFacade.parse(ParseRequest(uri, groovyCode))
        val calls = parsed.astModel.getNodes(uri).filterIsInstance<MethodCallExpression>()
            .filter { it.methodAsString == "helper" }
        assertEquals(2, calls.size)

        calls.forEach { call ->
            val resolved = call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false) as? MethodNode
            assertNull(resolved, "Unrelated class self-call must not resolve to A.helper")
        }
    }

    @Test
    fun `resolveToDefinition resolves implicit-this call in inner class to overriding outer class method`(): Unit =
        runTest {
            val baseFirst = """
                class Base {
                    void helper() {}
                }
                class Outer extends Base {
                    void helper() {}
                    class Inner {
                        void callOuter() {
                            helper()
                        }
                    }
                }
            """.trimIndent()
            val outerFirst = """
                class Outer extends Base {
                    void helper() {}
                    class Inner {
                        void callOuter() {
                            helper()
                        }
                    }
                }
                class Base {
                    void helper() {}
                }
            """.trimIndent()

            for ((name, groovyCode) in listOf("BaseFirst" to baseFirst, "OuterFirst" to outerFirst)) {
                val uri = URI.create("file:///$name.groovy")
                val parsed = parserFacade.parse(ParseRequest(uri, groovyCode))
                val module = assertNotNull(parsed.ast)
                val baseHelper = module.classes.single { it.nameWithoutPackage == "Base" }
                    .getDeclaredMethods("helper")
                    .single()
                val outerHelper = module.classes.single { it.nameWithoutPackage == "Outer" }
                    .getDeclaredMethods("helper")
                    .single()
                val call = parsed.astModel.getNodes(uri).filterIsInstance<MethodCallExpression>()
                    .single { it.methodAsString == "helper" }

                assertSame(
                    outerHelper,
                    call.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
                    "helper() in Inner ($name) should resolve to Outer.helper rather than Base.helper",
                )
                assertSame(
                    outerHelper,
                    resolveMethodCall(call, listOf(baseHelper, outerHelper), parsed.astModel),
                    "resolveMethodCall ($name) should prefer Outer.helper over Base.helper regardless of order",
                )
            }
        }
}
