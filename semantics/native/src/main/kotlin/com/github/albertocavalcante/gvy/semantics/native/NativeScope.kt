// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.semantics.SemanticType
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.VariableExpression
import java.util.Collections.synchronizedMap
import java.util.WeakHashMap

/**
 * Detached scope state cached softly by [GroovySemantics]. Holds no strong reference to
 * [ModuleNode], so retired modules remain immediately collectible by GC while live modules'
 * populated declaration scopes survive minor GCs.
 */
internal class CachedScope(
    private val variables: Map<String, SemanticType>,
    private val declarations: MutableMap<Variable, SemanticType>,
    private val ambiguousNames: Set<String>,
    val isStaticCompilation: Boolean,
) {
    fun attachTo(module: ModuleNode): NativeScope = NativeScope.fromCached(
        moduleNode = module,
        variables = variables.toMutableMap(),
        declarations = declarations,
        ambiguousNames = ambiguousNames.toMutableSet(),
    )
}

/**
 * Scope tracking for variable resolution in native Groovy AST.
 * Supports module-level resolution for field and method lookups.
 *
 * An externally held scope owns its module. GroovySemantics caches contexts via weak references
 * and detached declaration scopes via soft references, so its cache never keeps retired modules alive.
 */
class NativeScope private constructor(
    private val parent: NativeScope?,
    private val variables: MutableMap<String, SemanticType> = mutableMapOf(),
    val currentModule: ModuleNode? = null,
    private val declarations: MutableMap<Variable, SemanticType> = synchronizedMap(WeakHashMap()),
    private val ambiguousNames: MutableSet<String> = mutableSetOf(),
) {

    internal fun lookupDeclaration(variable: VariableExpression): SemanticType? =
        declarations[variable] ?: parent?.lookupDeclaration(variable)

    internal fun defineDeclaration(variable: Variable, type: SemanticType) {
        if (!declarations.containsKey(variable)) {
            val name = variable.name
            if (name in variables || name in ambiguousNames) {
                variables.remove(name)
                ambiguousNames.add(name)
            } else {
                variables[name] = type
            }
        }
        declarations[variable] = type
    }

    internal fun lookupUnbound(name: String): SemanticType? = if (currentModule == null) lookupVariable(name) else null

    /**
     * Look up a variable by name in this scope or parent scopes.
     */
    fun lookupVariable(name: String): SemanticType? = variables[name] ?: parent?.lookupVariable(name)

    /**
     * Define a variable in this scope.
     */
    fun defineVariable(name: String, type: SemanticType) {
        variables[name] = type
    }

    internal fun toCached(isStaticCompilation: Boolean): CachedScope = CachedScope(
        variables = variables.toMap(),
        declarations = declarations,
        ambiguousNames = ambiguousNames.toSet(),
        isStaticCompilation = isStaticCompilation,
    )

    /**
     * Create a child scope.
     * Propagates module reference from parent.
     */
    fun child(): NativeScope = NativeScope(parent = this, currentModule = this.currentModule)

    companion object {
        /**
         * Create a root scope from a ClassNode.
         * Includes class fields as variables.
         */
        fun fromClass(classNode: ClassNode): NativeScope {
            val scope = NativeScope(parent = null)

            // Add fields
            for (field in classNode.fields) {
                val type = NativeTypeContext.fromClassNode(field.type)
                scope.defineVariable(field.name, type)
            }

            return scope
        }

        /**
         * Create a scope for a method.
         * Includes parameters.
         */
        fun fromMethod(methodNode: MethodNode, parent: NativeScope): NativeScope {
            val scope = parent.child()

            // Add parameters
            for (param in methodNode.parameters) {
                val type = NativeTypeContext.fromClassNode(param.type)
                scope.defineVariable(param.name, type)
            }

            return scope
        }

        /**
         * Create an empty root scope.
         */
        fun empty(): NativeScope = NativeScope(parent = null)

        /**
         * Create a root scope from a module.
         * Enables module-level resolution for fields and methods.
         */
        fun fromModule(moduleNode: ModuleNode): NativeScope = NativeScope(
            parent = null,
            currentModule = moduleNode,
        )

        internal fun fromCached(
            moduleNode: ModuleNode,
            variables: MutableMap<String, SemanticType>,
            declarations: MutableMap<Variable, SemanticType>,
            ambiguousNames: MutableSet<String>,
        ): NativeScope = NativeScope(
            parent = null,
            variables = variables,
            currentModule = moduleNode,
            declarations = declarations,
            ambiguousNames = ambiguousNames,
        )
    }
}
