// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResolutionNodeUtilsTest {

    private val parser = GroovyParserFacade()

    private fun parse(content: String) = parser.parse(
        ParseRequest(
            uri = URI.create("file:///Test.groovy"),
            content = content,
        ),
    )

    @Test
    fun `a bound variable is not a class even when its name matches its type`() {
        val variable = VariableExpression("String", ClassHelper.STRING_TYPE).apply { accessedVariable = this }
        assertNull(referencedClass(variable))
        assertNull(referencedClass(PropertyExpression(variable, "bytes")))
        assertNull(referencedClass(MethodCallExpression(variable, "trim", ArgumentListExpression.EMPTY_ARGUMENTS)))
    }

    @Test
    fun `only a class literal wrapper can supply a class through its type argument`() {
        fun reference(raw: Class<*>): VariableExpression {
            val type = ClassHelper.make(raw).plainNodeReference
            type.genericsTypes = arrayOf(GenericsType(ClassHelper.STRING_TYPE))
            return VariableExpression("String", type)
        }
        assertEquals("java.lang.String", referencedClass(reference(Class::class.java))?.value)
        assertNull(referencedClass(reference(List::class.java)))
    }

    @Test
    fun `spread access cannot prove the element class`() {
        val target = ClassExpression(ClassHelper.STRING_TYPE)
        val call = MethodCallExpression(target, "trim", ArgumentListExpression.EMPTY_ARGUMENTS)
        call.isSpreadSafe = true
        assertNull(referencedClass(call))
        assertNull(referencedClass(PropertyExpression(target, "bytes").apply { isSpreadSafe = true }))
    }

    @Test
    fun `partial source retains bare class candidates and star imports have no owner class`() {
        assertEquals("Widget", referencedClass(VariableExpression("Widget"))?.value)
        assertNull(referencedClass(VariableExpression("widget")))
        assertNull(referencedClass(ImportNode("com.example.")))
        assertEquals("java.lang.String", referencedClass(ImportNode(ClassHelper.STRING_TYPE))?.value)
    }

    @Nested
    inner class ImportNodeTests {
        @Test
        fun `a static member with the same name as its class preserves the owner`() {
            val owner = ClassHelper.make("app.Widget")
            val node = ImportNode(owner, "Widget", "factory")
            assertEquals("app.Widget", referencedClass(node)?.value)
        }

        @Test
        fun `referencedClass returns the owner of a static import`() {
            val content = """
                import static com.example.Util.helper

                class Example {
                }
            """.trimIndent()

            val result = parse(content)
            val importNode = result.ast?.staticImports?.values?.firstOrNull()
            assertNotNull(importNode)
            assertEquals("helper", importNode.fieldName)
            assertEquals("com.example.Util", referencedClass(importNode)?.value)
        }
    }

    @Nested
    inner class StaticMethodCallTests {
        @Test
        fun `referencedClass returns class name for static method call on class`() {
            // Math.abs() is parsed as MethodCallExpression with ClassExpression receiver
            val content = """
                class Test {
                    def foo() {
                        Math.abs(-1)
                    }
                }
            """.trimIndent()

            val result = parse(content)
            val classNode = result.ast?.classes?.first()
            val method = classNode?.methods?.find { it.name == "foo" }
            val block = method?.code as? BlockStatement
            val stmt = block?.statements?.firstOrNull() as? ExpressionStatement
            val expr = stmt?.expression as? MethodCallExpression

            assertNotNull(expr, "Expected MethodCallExpression for Math.abs()")
            val className = referencedClass(expr)?.value
            assertNotNull(className, "Expected class name to be extracted")
            assertTrue(
                className == "Math" || className == "java.lang.Math",
                "Expected Math or java.lang.Math but was $className",
            )
        }
    }

    @Nested
    inner class MethodCallExpressionTests {
        @Test
        fun `referencedClass returns class from ClassExpression receiver`() {
            val content = """
                class Test {
                    def foo() {
                        String.valueOf(123)
                    }
                }
            """.trimIndent()

            val result = parse(content)
            val classNode = result.ast?.classes?.first()
            val method = classNode?.methods?.find { it.name == "foo" }
            val block = method?.code as? BlockStatement
            val stmt = block?.statements?.firstOrNull() as? ExpressionStatement
            val expr = stmt?.expression as? MethodCallExpression

            assertNotNull(expr, "Expected MethodCallExpression")
            // Parser returns simple name; resolution strategies handle FQN lookup
            val className = referencedClass(expr)?.value
            assertNotNull(className)
            assertTrue(
                className == "String" || className == "java.lang.String",
                "Expected String or java.lang.String but was $className",
            )
        }
    }

    @Nested
    inner class PropertyExpressionTests {
        @Test
        fun `referencedClass returns class from PropertyExpression on class`() {
            val content = """
                class Test {
                    def foo() {
                        System.out
                    }
                }
            """.trimIndent()

            val result = parse(content)
            val classNode = result.ast?.classes?.first()
            val method = classNode?.methods?.find { it.name == "foo" }
            val block = method?.code as? BlockStatement
            val stmt = block?.statements?.firstOrNull() as? ExpressionStatement
            val expr = stmt?.expression as? PropertyExpression

            assertNotNull(expr, "Expected PropertyExpression")
            // Parser returns simple name; resolution strategies handle FQN lookup
            val className = referencedClass(expr)?.value
            assertNotNull(className)
            assertTrue(
                className == "System" || className == "java.lang.System",
                "Expected System or java.lang.System but was $className",
            )
        }
    }
}
