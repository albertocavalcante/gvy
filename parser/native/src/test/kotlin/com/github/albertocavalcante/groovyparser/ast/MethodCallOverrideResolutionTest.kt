// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.net.URI

class MethodCallOverrideResolutionTest {
    private val parser = GroovyParserFacade()

    @Test
    fun `resolveToDefinition resolves subclass override of superclass default-parameter signature`() {
        val code = """
            class Base {
                void helper(int x = 1) {}
            }
            class Child extends Base {
                void helper() {}
                void run(List args) {
                    this.helper()
                    this.helper(*args)
                }
            }
        """.trimIndent()
        val (uri, parsed) = parse("SuperDefaultOverride", code)
        val calls = parsed.callsNamed(uri, "helper")
        assertSame(
            parsed.declaredMethod("Child", "helper"),
            calls[0].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "Child.helper() overrides Base.helper(int x = 1)'s generated zero-arg signature",
        )
        assertNull(
            calls[1].resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "Spread call this.helper(*args) may pass 0 or 1 args and must stay ambiguous",
        )
    }

    @Test
    fun `resolveToDefinition preserves varargs and implicit-null overrides`() {
        val code = """
            class Base {
                void collect(Object... xs) {}
                void greet(String s) {}
            }
            class Child extends Base {
                void collect(Object... xs) {}
                void greet(String s) {}
                void run() {
                    this.collect(1, 2)
                    this.greet()
                }
            }
        """.trimIndent()
        val (uri, parsed) = parse("VarargsAndNullOverride", code)
        assertSame(
            parsed.declaredMethod("Child", "collect"),
            parsed.callsNamed(uri, "collect").single()
                .resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "Varargs override Child.collect(Object...) must still override Base.collect(Object...) at arity 2",
        )
        assertSame(
            parsed.declaredMethod("Child", "greet"),
            parsed.callsNamed(uri, "greet").single()
                .resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "Implicit-null call must still resolve to overriding Child.greet(String)",
        )
    }

    private fun parse(name: String, code: String): Pair<URI, ParseResult> {
        val uri = URI.create("file:///test/$name.groovy")
        return uri to parser.parse(ParseRequest(uri, code))
    }

    private fun ParseResult.declaredMethod(className: String, methodName: String): MethodNode =
        requireNotNull(ast).classes.single { it.name == className }.methods.single { it.name == methodName }

    private fun ParseResult.callsNamed(uri: URI, name: String): List<MethodCallExpression> =
        astModel.getNodes(uri).filterIsInstance<MethodCallExpression>().filter { it.methodAsString == name }
}
