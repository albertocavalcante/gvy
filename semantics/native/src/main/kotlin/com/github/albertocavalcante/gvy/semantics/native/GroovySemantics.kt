// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.resolution.TypeSolver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.TypeLub
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculatorRegistry
import com.github.albertocavalcante.gvy.semantics.calculator.TypeResult
import com.github.albertocavalcante.gvy.semantics.workspace.MemberLookup
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.lang.ref.SoftReference
import java.lang.ref.WeakReference
import java.util.Collections.synchronizedMap
import java.util.WeakHashMap
import java.util.concurrent.CancellationException

/**
 * Main entry point for semantic analysis of Groovy code.
 *
 * Inspired by rust-analyzer's Semantics and JavaParser's JavaSymbolSolver.
 *
 * Usage:
 * ```kotlin
 * val semantics = GroovySemantics(typeSolver)
 * semantics.inject(moduleNode)
 *
 * val type = semantics.resolveType(expression, moduleNode)
 * ```
 */
class GroovySemantics(
    private val typeSolver: TypeSolver,
    private val calculatorRegistry: TypeCalculatorRegistry = NativeCalculators.createRegistry(),
    private val workspaceMemberLookup: MemberLookup? = null,
) {
    private companion object {
        const val MAX_CONTEXT_BUILD_ATTEMPTS = 3
    }

    private class BuiltContext(val context: NativeTypeContext, val cachedScope: CachedScope)

    // Weak context values break the context -> scope -> module back-reference so retired modules
    // remain collectible immediately. Detached scope state is cached via SoftReference so live
    // modules survive minor GCs without re-walking declarations while remaining evictable under
    // memory pressure.
    private val contextCache = synchronizedMap(WeakHashMap<ModuleNode, WeakReference<NativeTypeContext>>())
    private val scopeCache = WeakHashMap<ModuleNode, SoftReference<CachedScope>>()

    // The workspace version each cached context was built at; guarded by the contextCache lock. Locals typed from
    // other files are baked into a context, so it is rebuilt once the workspace has changed (never served stale).
    private val contextVersions = WeakHashMap<ModuleNode, Long>()

    /**
     * Inject semantics into a parsed module.
     * After injection, semantic operations are available.
     */
    fun inject(module: ModuleNode) {
        acquireContext(module)
    }

    private fun acquireContext(module: ModuleNode): NativeTypeContext {
        var lastContext: NativeTypeContext? = null
        repeat(MAX_CONTEXT_BUILD_ATTEMPTS) {
            if (Thread.currentThread().isInterrupted) throw CancellationException("Semantic context build interrupted")
            val workspaceVersion = workspaceMemberLookup?.version ?: 0L
            lookupCachedContext(module, workspaceVersion)?.let { return it }
            // Build outside the lock; unrelated modules must not wait for local type inference.
            val scope = buildRootScope(module)
            val isStaticCompilation = hasCompileStatic(module)
            val context = NativeTypeContext(
                typeSolver = typeSolver,
                calculatorRegistry = calculatorRegistry,
                scope = scope,
                isStaticCompilation = isStaticCompilation,
                workspaceMemberLookup = workspaceMemberLookup,
            )
            populateDeclarations(module, scope, context)
            lastContext = context
            if (Thread.currentThread().isInterrupted) throw CancellationException("Semantic context build interrupted")

            val built = BuiltContext(context, scope.toCached(isStaticCompilation))
            publishContext(module, workspaceVersion, built)?.let { return it }
        }
        // Workspace version kept advancing concurrently across all retry attempts.
        // Return the freshest built context uncached rather than failing the request.
        return checkNotNull(lastContext)
    }

    private fun lookupCachedContext(module: ModuleNode, workspaceVersion: Long): NativeTypeContext? =
        synchronized(contextCache) {
            if (contextVersions[module] != workspaceVersion) {
                null
            } else {
                contextCache[module]?.get() ?: scopeCache[module]?.get()?.let { cachedScope ->
                    NativeTypeContext(
                        typeSolver = typeSolver,
                        calculatorRegistry = calculatorRegistry,
                        scope = cachedScope.attachTo(module),
                        isStaticCompilation = cachedScope.isStaticCompilation,
                        workspaceMemberLookup = workspaceMemberLookup,
                    ).also { contextCache[module] = WeakReference(it) }
                }
            }
        }

    private fun publishContext(module: ModuleNode, workspaceVersion: Long, built: BuiltContext): NativeTypeContext? =
        synchronized(contextCache) {
            if ((workspaceMemberLookup?.version ?: 0L) != workspaceVersion) {
                null
            } else {
                val cached = contextCache[module]?.get()
                if (cached != null && contextVersions[module] == workspaceVersion) {
                    cached
                } else {
                    contextCache[module] = WeakReference(built.context)
                    scopeCache[module] = SoftReference(built.cachedScope)
                    contextVersions[module] = workspaceVersion
                    built.context
                }
            }
        }

    private fun populateDeclarations(module: ModuleNode, scope: NativeScope, context: NativeTypeContext) {
        val visitor = object : CodeVisitorSupport() {
            override fun visitDeclarationExpression(expression: DeclarationExpression) {
                if (expression.isMultipleAssignmentDeclaration) {
                    expression.destructuredVariableTypes(context).forEach { (variable, type) ->
                        scope.defineDeclaration(variable, type)
                    }
                } else {
                    (expression.leftExpression as? VariableExpression)?.let { variable ->
                        scope.defineDeclaration(
                            variable,
                            calculatorRegistry.calculate(expression, context),
                        )
                    }
                }
                super.visitDeclarationExpression(expression)
            }

            override fun visitClosureExpression(expression: ClosureExpression) {
                expression.parameters?.forEach { scope.defineDeclaration(it, NativeTypeContext.fromClassNode(it.type)) }
                super.visitClosureExpression(expression)
            }
        }
        module.statementBlock?.visit(visitor)
        module.classes.forEach { cls ->
            cls.fields.forEach { field ->
                scope.defineDeclaration(field, NativeTypeContext.fromClassNode(field.type))
                field.initialExpression?.visit(visitor)
            }
            (cls.methods + cls.declaredConstructors).forEach { method ->
                method.parameters.forEach { scope.defineDeclaration(it, NativeTypeContext.fromClassNode(it.type)) }
                method.code?.visit(visitor)
            }
        }
    }

    /**
     * Resolve the type of an AST node using the specified module's context.
     */
    fun resolveType(node: ASTNode, module: ModuleNode): SemanticType {
        val context = acquireContext(module)
        return calculatorRegistry.calculate(node, context)
    }

    /**
     * Resolve the type of an AST node with explicit module, returning Either.
     */
    fun resolveTypeResult(node: ASTNode, module: ModuleNode): TypeResult {
        val context = acquireContext(module)
        return calculatorRegistry.calculateResult(node, context)
    }

    /**
     * Check if a type is assignable to another.
     */
    fun isAssignableTo(from: SemanticType, to: SemanticType): Boolean {
        // Basic implementation - can be extended
        if (from == to) return true
        if (to == SemanticType.Dynamic()) return true
        if (from is SemanticType.Null && to is SemanticType.Known) return true
        // TODO: Add more assignability rules
        return false
    }

    /**
     * Compute least upper bound of types.
     */
    fun lub(types: List<SemanticType>): SemanticType {
        // Assuming TypeLub is available via import
        return TypeLub.lub(types)
    }

    private fun buildRootScope(module: ModuleNode): NativeScope = NativeScope.fromModule(module)

    private fun hasCompileStatic(module: ModuleNode): Boolean {
        // Check for @CompileStatic annotation on classes
        return module.classes.any { cls ->
            cls.annotations.any {
                it.classNode.name.endsWith("CompileStatic")
            }
        }
    }

    /**
     * Get the type context for a module.
     * Ensures the module is injected first.
     *
     * @param module The module to get context for
     * @return The NativeTypeContext, or null if injection failed
     */
    fun getContext(module: ModuleNode): NativeTypeContext? = acquireContext(module)
}
