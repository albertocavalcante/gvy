// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

// TODO(#3031): Cover ambiguous overloads and same-name methods on unrelated owners.
class StaticMethodCallResolutionTest {

    private val parserFacade = GroovyParserFacade()

    private fun parse(name: String, code: String): Pair<URI, ParseResult> {
        val uri = URI.create("file:///$name.groovy")
        return uri to parserFacade.parse(ParseRequest(uri, code, compilePhase = Phases.SEMANTIC_ANALYSIS))
    }

    private fun ParseResult.declaredMethod(className: String, methodName: String): MethodNode {
        val module = assertNotNull(ast)
        return module.classes.single { it.nameWithoutPackage == className }
            .getDeclaredMethods(methodName)
            .single()
    }

    @Test
    fun `resolveToDefinition resolves implicit static method call to same-class declaration`(): Unit = runTest {
        val code = "class Edit { static String value() { 'x' }; static String call() { value() } }"
        val (uri, parsed) = parse("Edit", code)
        val valueMethod = parsed.declaredMethod("Edit", "value")
        val staticCall = parsed.astModel.getNodes(uri)
            .filterIsInstance<StaticMethodCallExpression>()
            .single { it.method == "value" }

        assertSame(
            valueMethod,
            staticCall.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "Implicit same-class static call should resolve to Edit.value() rather than itself",
        )
    }

    @Test
    fun `resolveToDefinition resolves overloaded and inherited static method calls by arity`(): Unit = runTest {
        val code = """
            class Base {
                static String value() { 'base' }
                static String value(int n) { n.toString() }
            }
            class Sub extends Base {
                static String callZero() { value() }
                static String callOne() { value(1) }
            }
        """.trimIndent()
        val (uri, parsed) = parse("InheritedStaticCalls", code)
        val module = assertNotNull(parsed.ast)
        val baseClass = module.classes.single { it.nameWithoutPackage == "Base" }
        val zeroArg = baseClass.getDeclaredMethods("value").single { it.parameters.isEmpty() }
        val oneArg = baseClass.getDeclaredMethods("value").single { it.parameters.size == 1 }
        val calls = parsed.astModel.getNodes(uri)
            .filterIsInstance<StaticMethodCallExpression>()
            .filter { it.method == "value" }
            .sortedBy { it.lineNumber }
        assertEquals(2, calls.size)

        assertSame(zeroArg, calls[0].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
        assertSame(oneArg, calls[1].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false))
    }

    @Test
    fun `resolveToDefinition returns null instead of self for external static import call`(): Unit = runTest {
        val code = """
            import static java.lang.Math.abs
            class ExternalStatic {
                static int call() { abs(-1) }
            }
        """.trimIndent()
        val (uri, parsed) = parse("ExternalStatic", code)
        val staticCall = parsed.astModel.getNodes(uri)
            .filterIsInstance<StaticMethodCallExpression>()
            .single { it.method == "abs" }

        assertNull(
            staticCall.resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "External static import call must return null so downstream strategies can resolve it",
        )
    }
}
