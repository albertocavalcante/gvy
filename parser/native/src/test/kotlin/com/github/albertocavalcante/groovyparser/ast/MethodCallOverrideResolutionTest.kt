// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.Phases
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

    @Test
    fun `resolveToDefinition prefers subclass trait and concrete default method over superclass`() {
        val traitOverridesBase = """
            class Base {
                void work() {}
            }
            trait T {
                void work() {}
            }
            class Child extends Base implements T {
                void run() { this.work() }
            }
        """.trimIndent()
        for (phase in listOf(Phases.CONVERSION, Phases.CANONICALIZATION)) {
            val (tbUri, tbParsed) = parse("TraitOverridesBase", traitOverridesBase, phase)
            assertSame(
                tbParsed.declaredMethod("T", "work"),
                tbParsed.callsNamed(tbUri, "work").single()
                    .resolveToDefinition(tbParsed.astModel, tbParsed.symbolTable, strict = false),
                "Trait T implemented on Child must override Base.work() at phase $phase",
            )
        }

        val defaultOverridesAbstract = """
            abstract class Base {
                abstract void work()
            }
            interface I {
                default void work() {}
            }
            class Child extends Base implements I {
                void run() { this.work() }
            }
        """.trimIndent()
        val (daUri, daParsed) = parse("DefaultOverridesAbstract", defaultOverridesAbstract)
        assertSame(
            daParsed.declaredMethod("I", "work"),
            daParsed.callsNamed(daUri, "work").single()
                .resolveToDefinition(daParsed.astModel, daParsed.symbolTable, strict = false),
            "Concrete interface default method must override abstract Base.work()",
        )

        val subOverridesInheritedTrait = """
            trait T {
                void work() {}
            }
            class Mid implements T {}
            class Sub extends Mid {
                void work() {}
                void run() { this.work() }
            }
        """.trimIndent()
        for (phase in listOf(Phases.CONVERSION, Phases.CANONICALIZATION)) {
            val (stUri, stParsed) = parse("SubOverridesInheritedTrait", subOverridesInheritedTrait, phase)
            assertSame(
                stParsed.declaredMethod("Sub", "work"),
                stParsed.callsNamed(stUri, "work").single()
                    .resolveToDefinition(stParsed.astModel, stParsed.symbolTable, strict = false),
                "Sub.work() must override trait T inherited via Mid at phase $phase",
            )
        }
    }

    @Test
    fun `implicit-null fallback in an inner class takes precedence over an outer zero-arg method`() {
        val code = """
            class Outer {
                String hi() { 'outer' }
                class Inner {
                    String hi(String s) { 'inner' }
                    String run() { this.hi() }
                }
            }
        """.trimIndent()
        val (uri, parsed) = parse("InnerImplicitNullPrecedence", code)
        val innerHi = requireNotNull(parsed.ast).classes
            .single { it.name == "Outer\$Inner" }
            .methods.single { it.name == "hi" }
        assertSame(
            innerHi,
            parsed.callsNamed(uri, "hi").single()
                .resolveToDefinition(parsed.astModel, parsed.symbolTable, strict = false),
            "this.hi() inside Inner should match Inner.hi(String) via implicit null before Outer.hi()",
        )
    }

    private fun parse(name: String, code: String, phase: Int = Phases.CANONICALIZATION): Pair<URI, ParseResult> {
        val uri = URI.create("file:///test/$name.groovy")
        return uri to parser.parse(ParseRequest(uri, code, compilePhase = phase))
    }

    private fun ParseResult.declaredMethod(className: String, methodName: String): MethodNode =
        requireNotNull(ast).classes.single { it.name == className }.methods.single { it.name == methodName }

    private fun ParseResult.callsNamed(uri: URI, name: String): List<MethodCallExpression> = astModel.getNodes(uri)
        .filterIsInstance<MethodCallExpression>()
        .filter { it.methodAsString == name }
        .sortedBy { it.lineNumber }
}
