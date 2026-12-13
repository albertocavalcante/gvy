// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.db

import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.SimpleClassName
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import java.util.Collections
import java.util.IdentityHashMap

/** Source parameter names and their types as seen from the receiver. */
data class SourceMethod(val parameterNames: List<String>, val parameterTypes: List<String>, val isStatic: Boolean)

/** Request-local source lookup. A held declaration replaces its workspace copy, including its parent edges. */
class SourceMethods(
    held: List<ClassNode>,
    workspace: List<ClassNode>,
    private val defaultTypes: Map<String, String> = emptyMap(),
) {
    private val classes = workspace.byName() + held.byName()
    private val bySimpleName by lazy { classes.values.flatten().groupBy { it.nameWithoutPackage } }
    private val facts = IdentityHashMap<ClassNode, SourceOwner>()
    private val signatures = IdentityHashMap<ClassNode, Map<String, List<SourceMethod>>>()

    private fun List<ClassNode>.byName(): Map<String, List<ClassNode>> {
        // Nested classes can appear in both the module and its inner-class traversal.
        val seen = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
        return filter(seen::add).groupBy { it.name }
    }

    fun hasUniqueClass(name: QualifiedClassName): Boolean = classes[name.value]?.size == 1

    /** Only the initial receiver may use the caller's simple-name fallback. Parent edges must be exact. */
    fun find(receiver: QualifiedClassName, exact: Boolean, name: String): List<SourceMethod> {
        val roots = classes[receiver.value]?.takeIf { exact } ?: bySimpleName[receiver.simpleName.value].orEmpty()
        return roots.flatMap { signatures.getOrPut(it) { collect(it) }[name].orEmpty() }
    }

    private fun collect(root: ClassNode): Map<String, List<SourceMethod>> {
        val owner = Symbol.ofClass(root.name).id
        val chain = sourceHierarchy(owner) { id ->
            val node = if (id == owner) root else classes[Symbol(id).ownerClassName]?.singleOrNull()
            node?.let { facts.getOrPut(it) { SourceOwner(it) } }
        }
        val methods = mutableMapOf<String, MutableList<SourceMethod>>()
        fun add(node: MethodNode, types: List<String>) {
            val signature = SourceMethod(node.parameters.map { it.name }, types, node.isStatic)
            methods.getOrPut(node.name) { mutableListOf() }.add(signature)
        }
        val declaring = chain.getValue(owner)
        root.methods.forEach { method -> add(method, method.parameters.map { declaring.qualify(it.type.name) }) }
        InheritedLookup(
            owner,
            chain,
            onMethod = { method, parameters ->
                add(method, parameters.map { it.name + "[]".repeat(it.dimensions) })
            },
        ).collect()
        return methods
    }

    private inner class SourceOwner(private val node: ClassNode) : MethodOwner<MethodNode> {
        private val declared = node.methods.filter { it.declaringClass == node && !it.isSynthetic }
        private val imports = node.module?.imports.orEmpty().associate { it.alias to it.className }
        override val type = with(ImplementationFacts) {
            node.fact(declared) { parent ->
                // Closed-file indexing can stop before Groovy qualifies parent names.
                val name = parent.name
                val qualified = when {
                    '.' in name || parent.isPrimaryClassNode -> name
                    else -> imports[name] ?: SimpleClassName(name).inPackage(node.packageName).value
                }
                Symbol.ofClass(qualified).id
            }
        }.let { raw ->
            raw.copy(
                parentArguments = raw.parentArguments.mapValues { (_, args) -> args.map(::qualifyReference) },
                parameterDefaults = raw.parameterDefaults.mapValues { qualify(it.value) },
                methods = raw.methods.map { method ->
                    method.copy(
                        parameterTypes = method.parameterTypes.map(::qualify),
                        parameterReferences = method.parameterReferences.map(::qualifyReference),
                    )
                },
            )
        }

        private fun qualifyReference(ref: ImplementationTypeReference): ImplementationTypeReference =
            if (ref.isVariable) ref else ref.copy(name = qualify(ref.name))

        fun qualify(name: String): String {
            if ('.' in name) return name
            val base = name.substringBefore('[')
            val local = SimpleClassName(base).inPackage(node.packageName).value
            val resolved = imports[base] ?: local.takeIf { it in classes } ?: defaultTypes[base] ?: base
            return resolved + name.removePrefix(base)
        }

        override val methods = type.methods.zip(declared)
    }
}
