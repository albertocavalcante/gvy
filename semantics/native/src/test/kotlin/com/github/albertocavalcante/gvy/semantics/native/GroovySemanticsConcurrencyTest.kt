// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.resolution.TypeSolver
import com.github.albertocavalcante.groovyparser.resolution.declarations.ResolvedTypeDeclaration
import com.github.albertocavalcante.groovyparser.resolution.model.SymbolReference
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.TypeConstants
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculatorRegistry
import com.github.albertocavalcante.gvy.semantics.calculator.TypeContext
import com.github.albertocavalcante.gvy.semantics.workspace.MemberInfo
import com.github.albertocavalcante.gvy.semantics.workspace.MemberLookup
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GroovySemanticsConcurrencyTest {

    private val parser = GroovyParserFacade()

    private val stubSolver = object : TypeSolver {
        override var parent: TypeSolver? = null
        override fun tryToSolveType(name: String): SymbolReference<ResolvedTypeDeclaration> = SymbolReference.unsolved()
    }

    @Test
    fun `continuous workspace changes return uncached context rather than throwing or caching stale types`() {
        val version = AtomicLong()
        val lookup = object : MemberLookup {
            override val version: Long get() = version.get()
            override fun findField(classFqn: String, fieldName: String): MemberInfo? = null
            override fun findMethod(classFqn: String, methodName: String, arity: Int?): MemberInfo? = null
            override fun getAllMembers(classFqn: String, includeInherited: Boolean): List<MemberInfo> = emptyList()
        }
        val calculator = object : TypeCalculator<DeclarationExpression> {
            override val nodeType = DeclarationExpression::class
            override fun calculate(node: DeclarationExpression, context: TypeContext): SemanticType {
                version.incrementAndGet()
                return TypeConstants.INT
            }
        }
        val registry = TypeCalculatorRegistry.builder().register(calculator).build()
        val semantics = GroovySemantics(stubSolver, registry, lookup)
        val module = parse("class Holder { def run() { def x = 1 } }")
        val context = checkNotNull(semantics.getContext(module))
        assertEquals(3L, version.get())
        assertEquals(0, cacheSize(semantics))
        val body = module.classes.first {
            it.name == "Holder"
        }.methods.first { it.name == "run" }.code as BlockStatement
        val declaration = (body.statements.first() as ExpressionStatement).expression as DeclarationExpression
        assertEquals(TypeConstants.INT, context.lookupDeclaration(declaration.variableExpression))
    }

    @Test
    fun `softly cached declaration scope survives weak context clearance for a live module`() {
        val evaluations = AtomicInteger()
        val calculator = object : TypeCalculator<DeclarationExpression> {
            override val nodeType = DeclarationExpression::class
            override fun calculate(node: DeclarationExpression, context: TypeContext): SemanticType {
                evaluations.incrementAndGet()
                return TypeConstants.STRING
            }
        }
        val registry = TypeCalculatorRegistry.builder().register(calculator).build()
        val semantics = GroovySemantics(stubSolver, registry)
        val module = parse("class Holder { def run() { def x = 'hello' } }")
        val body = module.classes.first {
            it.name == "Holder"
        }.methods.first { it.name == "run" }.code as BlockStatement
        val declaration = (body.statements.first() as ExpressionStatement).expression as DeclarationExpression

        val first = checkNotNull(semantics.getContext(module))
        assertEquals(TypeConstants.STRING, first.lookupDeclaration(declaration.variableExpression))
        assertEquals(1, evaluations.get())

        val field = GroovySemantics::class.java.getDeclaredField("contextCache")
        field.isAccessible = true
        val cache = field.get(semantics) as Map<*, *>
        (cache[module] as WeakReference<*>).clear()

        val reattached = checkNotNull(semantics.getContext(module))
        assertEquals(TypeConstants.STRING, reattached.lookupDeclaration(declaration.variableExpression))
        assertEquals(1, evaluations.get(), "SoftReference scope cache should avoid rebuilding declarations")
        Reference.reachabilityFence(module)
    }

    @Test
    fun `concurrent acquireContext and resolveType under workspace churn never throw IllegalStateException`() {
        val version = AtomicLong(1)
        val running = AtomicBoolean(true)
        val lookup = object : MemberLookup {
            override val version: Long get() = version.get()
            override fun findField(classFqn: String, fieldName: String): MemberInfo? = null
            override fun findMethod(classFqn: String, methodName: String, arity: Int?): MemberInfo? = null
            override fun getAllMembers(classFqn: String, includeInherited: Boolean): List<MemberInfo> = emptyList()
        }
        val semantics = GroovySemantics(stubSolver, workspaceMemberLookup = lookup)
        val modules = listOf(parse("def a = 'one'"), parse("def b = 42"), parse("def c = 'three'"))
        val expectedTypes = listOf(TypeConstants.STRING, TypeConstants.INT, TypeConstants.STRING)
        val exprs = modules.map { module ->
            val stmt = module.statementBlock.statements.first() as ExpressionStatement
            (stmt.expression as DeclarationExpression).rightExpression
        }
        val symbolNames = listOf("a", "b", "c")

        val churner = {
            while (running.get()) {
                version.incrementAndGet()
                Thread.yield()
            }
        }
        val workers = modules.indices.map { idx ->
            {
                repeat(150) {
                    val context = checkNotNull(semantics.getContext(modules[idx]))
                    assertTrue(context.lookupSymbol(symbolNames[idx]) != null)
                    assertEquals(expectedTypes[idx], semantics.resolveType(exprs[idx], modules[idx]))
                }
            }
        }
        val executor = Executors.newFixedThreadPool(workers.size + 1)
        try {
            val churnFuture = executor.submit(churner)
            val workerFutures = workers.map { task -> executor.submit(task) }
            workerFutures.forEach { it.get(30, TimeUnit.SECONDS) }
            running.set(false)
            churnFuture.get(10, TimeUnit.SECONDS)
        } finally {
            running.set(false)
            executor.shutdownNow()
        }
    }

    private fun parse(code: String): ModuleNode {
        val request = ParseRequest(
            URI.create("file:///ConcurrencyTest.groovy"),
            code,
            compilePhase = Phases.CANONICALIZATION,
        )
        val result = parser.parse(request)
        if (!result.isSuccessful) {
            error("Parse failed: " + result.diagnostics)
        }
        return result.ast!!
    }

    private fun cacheSize(semantics: GroovySemantics): Int {
        val field = GroovySemantics::class.java.getDeclaredField("contextCache")
        field.isAccessible = true
        return (field.get(semantics) as Map<*, *>).size
    }
}
