// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.test.ParserTestFixture
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Edge case tests for [AstPositionQuery] covering scenarios that can break
 * position-based node lookup (safe navigation, spread, GStrings, traits, etc.).
 */
class AstPositionQueryEdgeCaseTest {

    private val fixture = ParserTestFixture()

    @Test
    fun `find node in chained safe navigation - each part should be resolvable`() {
        // Safe navigation chains are common in Groovy - each ?. should be navigable
        val code = """
            class Config {
                Server server
            }
            class Server {
                String host
            }
            class Test {
                def getHost(Config config) {
                    return config?.server?.host
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val chainLine = code.lines().indexOfFirst { it.contains("config?.server?.host") }
        assertTrue(chainLine >= 0, "Expected to find safe navigation chain")
        val lineContent = code.lines()[chainLine]

        // Find "server" in the chain - should resolve to PropertyExpression
        val serverCol = lineContent.indexOf("server")
        assertTrue(serverCol >= 0, "Expected to find 'server' in chain")

        val serverNode = visitor.getNodeAt(uri, chainLine, serverCol + 2)
        // Should find something - PropertyExpression or the property name
        assertNotNull(serverNode, "Should find node at 'server' in safe navigation chain")
    }

    @Test
    fun `find node in spread operator expression`() {
        // Spread operator *.property is Groovy-specific
        val code = """
            class Person {
                String name
            }
            class Test {
                def getNames(List<Person> people) {
                    return people*.name
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val spreadLine = code.lines().indexOfFirst { it.contains("people*.name") }
        assertTrue(spreadLine >= 0, "Expected to find spread operator line")
        val lineContent = code.lines()[spreadLine]

        // Find "name" after spread operator
        val nameCol = lineContent.indexOf("name")
        assertTrue(nameCol >= 0, "Expected to find 'name' in spread expression")

        val nameNode = visitor.getNodeAt(uri, spreadLine, nameCol + 1)
        assertNotNull(nameNode, "Should find node at spread property 'name'")
    }

    @Test
    fun `find node in multi-line method chain - fluent API style`() {
        // Fluent APIs with line breaks are common - position tracking must work
        val code = """
            class Builder {
                Builder withName(String n) { this }
                Builder withAge(int a) { this }
                Object build() { null }
            }
            class Test {
                def create() {
                    new Builder()
                        .withName("test")
                        .withAge(25)
                        .build()
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        // Find withAge on its own line
        val withAgeLine = code.lines().indexOfFirst { it.contains(".withAge") }
        assertTrue(withAgeLine >= 0, "Expected to find .withAge line")
        val lineContent = code.lines()[withAgeLine]

        val withAgeCol = lineContent.indexOf("withAge")
        assertTrue(withAgeCol >= 0, "Expected to find 'withAge'")

        val node = visitor.getNodeAt(uri, withAgeLine, withAgeCol + 2)
        assertNotNull(node, "Should find node at 'withAge' in multi-line chain")
        // Should be MethodCallExpression or the method constant
        assertTrue(
            node is MethodCallExpression || node is ConstantExpression,
            "Expected method-related node, got ${node?.javaClass?.simpleName}",
        )
    }

    @Test
    fun `find node in GString with nested method call`() {
        // GStrings with complex expressions inside ${} are tricky
        val code = """
            class Person {
                String name
                String upperName() { name.toUpperCase() }
            }
            class Test {
                def greet(Person p) {
                    return "Hello ${"$"}{p.upperName()}!"
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val gstringLine = code.lines().indexOfFirst { it.contains("p.upperName()") }
        assertTrue(gstringLine >= 0, "Expected to find GString with method call")
        val lineContent = code.lines()[gstringLine]

        // Find upperName inside the GString
        val methodCol = lineContent.indexOf("upperName")
        assertTrue(methodCol >= 0, "Expected to find 'upperName' in GString")

        val node = visitor.getNodeAt(uri, gstringLine, methodCol + 2)
        assertNotNull(node, "Should find node at method call inside GString")
    }

    @Test
    fun `find node in command expression without parentheses`() {
        // Groovy allows method calls without parentheses (command expressions)
        val code = """
            class Test {
                def run() {
                    println "Hello World"
                    assert true
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val printlnLine = code.lines().indexOfFirst { it.contains("println") }
        assertTrue(printlnLine >= 0, "Expected to find println command")
        val lineContent = code.lines()[printlnLine]

        val printlnCol = lineContent.indexOf("println")
        assertTrue(printlnCol >= 0, "Expected to find 'println'")

        val node = visitor.getNodeAt(uri, printlnLine, printlnCol + 3)
        assertNotNull(node, "Should find node at command expression 'println'")
    }

    @Test
    fun `find node at inner class constructor call`() {
        // Inner class constructors have qualified names
        val code = """
            class Outer {
                class Inner {
                    String value
                }
            }
            class Test {
                def create(Outer outer) {
                    return new Outer.Inner()
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val constructorLine = code.lines().indexOfFirst { it.contains("new Outer.Inner()") }
        assertTrue(constructorLine >= 0, "Expected to find inner class constructor")
        val lineContent = code.lines()[constructorLine]

        // Find "Inner" in the constructor call
        val innerCol = lineContent.indexOf("Inner")
        assertTrue(innerCol >= 0, "Expected to find 'Inner' in constructor")

        val node = visitor.getNodeAt(uri, constructorLine, innerCol + 2)
        assertNotNull(node, "Should find node at inner class constructor")
    }

    @Test
    fun `find node at method with default parameters`() {
        // Default parameter values are Groovy-specific
        val code = """
            class Calculator {
                int add(int a = 0, int b = 0, int c = 0) {
                    return a + b + c
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val methodLine = code.lines().indexOfFirst { it.contains("int add") }
        assertTrue(methodLine >= 0, "Expected to find method with defaults")
        val lineContent = code.lines()[methodLine]

        // Find parameter 'b' with its default
        val paramBCol = lineContent.indexOf("int b")
        assertTrue(paramBCol >= 0, "Expected to find 'int b' parameter")

        // Query at 'b' position (not 'int')
        val bCol = lineContent.indexOf("int b") + 4
        val node = visitor.getNodeAt(uri, methodLine, bCol)
        assertNotNull(node, "Should find node at parameter 'b' with default value")
    }

    @Test
    fun `find node at named argument in method call`() {
        // Named arguments are common in Groovy builders and DSLs
        val code = """
            class Person {
                String name
                int age
            }
            class Test {
                def create() {
                    return new Person(name: "John", age: 30)
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val constructorLine = code.lines().indexOfFirst { it.contains("name: \"John\"") }
        assertTrue(constructorLine >= 0, "Expected to find named arguments")
        val lineContent = code.lines()[constructorLine]

        // Find "age" named argument key
        val ageCol = lineContent.indexOf("age:")
        assertTrue(ageCol >= 0, "Expected to find 'age:' named argument")

        val node = visitor.getNodeAt(uri, constructorLine, ageCol + 1)
        assertNotNull(node, "Should find node at named argument 'age'")
    }

    @Test
    fun `find node in closure with implicit it parameter`() {
        // Closures with implicit 'it' are idiomatic Groovy
        val code = """
            class Test {
                def process(List<String> items) {
                    items.findAll { it.startsWith("A") }
                          .collect { it.toUpperCase() }
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val closureLine = code.lines().indexOfFirst { it.contains("it.startsWith") }
        assertTrue(closureLine >= 0, "Expected to find closure with 'it'")
        val lineContent = code.lines()[closureLine]

        // Find "startsWith" method call on 'it'
        val methodCol = lineContent.indexOf("startsWith")
        assertTrue(methodCol >= 0, "Expected to find 'startsWith'")

        val node = visitor.getNodeAt(uri, closureLine, methodCol + 3)
        assertNotNull(node, "Should find node at method call on implicit 'it'")
    }

    @Test
    fun `find node at trait method implementation`() {
        // Traits are Groovy's way of doing mixins - method resolution can be complex
        val code = """
            trait Greetable {
                String greet() { "Hello" }
            }
            trait Nameable {
                abstract String getName()
            }
            class Person implements Greetable, Nameable {
                String name
                String getName() { name }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        // Find the trait method in Greetable
        val traitMethodLine = code.lines().indexOfFirst { it.contains("String greet()") }
        assertTrue(traitMethodLine >= 0, "Expected to find trait method")
        val lineContent = code.lines()[traitMethodLine]

        val greetCol = lineContent.indexOf("greet")
        assertTrue(greetCol >= 0, "Expected to find 'greet'")

        val node = visitor.getNodeAt(uri, traitMethodLine, greetCol + 2)
        assertNotNull(node, "Should find node at trait method 'greet'")
        assertTrue(
            node is MethodNode,
            "Expected MethodNode at trait method, got ${node?.javaClass?.simpleName}",
        )
    }

    @Test
    fun `find node at elvis operator in complex expression`() {
        // Elvis operator with method chains
        val code = """
            class Config {
                String getValue() { null }
                String getDefault() { "default" }
            }
            class Test {
                def load(Config config) {
                    return config?.getValue() ?: config?.getDefault() ?: "fallback"
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val elvisLine = code.lines().indexOfFirst { it.contains("getDefault()") }
        assertTrue(elvisLine >= 0, "Expected to find elvis expression")
        val lineContent = code.lines()[elvisLine]

        // Find getDefault in the elvis chain
        val getDefaultCol = lineContent.indexOf("getDefault")
        assertTrue(getDefaultCol >= 0, "Expected to find 'getDefault'")

        val node = visitor.getNodeAt(uri, elvisLine, getDefaultCol + 3)
        assertNotNull(node, "Should find node at method in elvis expression")
    }

    @Test
    fun `find node at array access with complex index`() {
        // Array access with expressions as indices
        val code = """
            class Matrix {
                int[][] data = [[1,2],[3,4]]
                int getIndex() { 0 }

                int get(int row) {
                    return data[row][getIndex()]
                }
            }
        """.trimIndent()

        val result = fixture.parse(code)
        assertTrue(result.isSuccessful)
        val visitor = result.astModel
        val uri = java.net.URI.create("file:///Test.groovy")

        val accessLine = code.lines().indexOfFirst { it.contains("data[row][getIndex()]") }
        assertTrue(accessLine >= 0, "Expected to find array access")
        val lineContent = code.lines()[accessLine]

        // Find getIndex inside array access
        val getIndexCol = lineContent.indexOf("getIndex")
        assertTrue(getIndexCol >= 0, "Expected to find 'getIndex'")

        val node = visitor.getNodeAt(uri, accessLine, getIndexCol + 3)
        assertNotNull(node, "Should find node at method call inside array access")
    }
}
