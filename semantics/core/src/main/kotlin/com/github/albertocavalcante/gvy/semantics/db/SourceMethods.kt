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
class SourceMethods private constructor(
    held: List<ClassNode>,
    eagerWorkspace: List<ClassNode>?,
    private val workspaceBySimpleName: ((String) -> List<ClassNode>)?,
    private val defaultTypes: Map<String, String>,
) {
    constructor(
        held: List<ClassNode>,
        workspace: List<ClassNode>,
        defaultTypes: Map<String, String> = emptyMap(),
    ) : this(held, eagerWorkspace = workspace, workspaceBySimpleName = null, defaultTypes = defaultTypes)

    constructor(
        held: List<ClassNode>,
        defaultTypes: Map<String, String> = emptyMap(),
        workspaceBySimpleName: (String) -> List<ClassNode>,
    ) : this(held, eagerWorkspace = null, workspaceBySimpleName = workspaceBySimpleName, defaultTypes = defaultTypes)

    private val heldByName = held.byName()
    private val heldBySimpleName by lazy { heldByName.values.flatten().groupBy { it.nameWithoutPackage } }
    private val eagerWorkspaceByName = eagerWorkspace?.byName()
    private val eagerWorkspaceBySimpleName by lazy {
        eagerWorkspaceByName?.values?.flatten()?.groupBy { it.nameWithoutPackage }
    }
    private val resolvedWorkspaceBySimpleName = HashMap<String, Map<String, List<ClassNode>>>()
    private val facts = IdentityHashMap<ClassNode, SourceOwner>()
    private val signatures = IdentityHashMap<ClassNode, Map<String, List<SourceMethod>>>()

    private fun List<ClassNode>.byName(): Map<String, List<ClassNode>> {
        // Nested classes can appear in both the module and its inner-class traversal.
        val seen = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
        return filter(seen::add).groupBy { it.name }
    }

    private fun workspaceClassesForSimpleName(simpleName: String): Map<String, List<ClassNode>> {
        val lookup = workspaceBySimpleName ?: return emptyMap()
        return resolvedWorkspaceBySimpleName.getOrPut(simpleName) {
            lookup(simpleName).filter { it.nameWithoutPackage == simpleName }.byName()
        }
    }

    private fun classesByExactName(qualifiedName: String): List<ClassNode>? = when {
        qualifiedName in heldByName -> heldByName[qualifiedName]
        eagerWorkspaceByName != null -> eagerWorkspaceByName[qualifiedName]
        else -> workspaceClassesForSimpleName(QualifiedClassName(qualifiedName).simpleName.value)[qualifiedName]
    }

    private fun classesBySimpleName(simpleName: String): List<ClassNode> {
        val heldMatches = heldBySimpleName[simpleName].orEmpty()
        val workspaceMatches = if (eagerWorkspaceByName != null) {
            eagerWorkspaceBySimpleName?.get(simpleName).orEmpty()
        } else {
            workspaceClassesForSimpleName(simpleName).values.flatten()
        }
        if (heldMatches.isEmpty()) return workspaceMatches
        return workspaceMatches.filter { it.name !in heldByName } + heldMatches
    }

    fun hasUniqueClass(name: QualifiedClassName): Boolean = classesByExactName(name.value)?.size == 1

    /** Only the initial receiver may use the caller's simple-name fallback. Parent edges must be exact. */
    fun find(receiver: QualifiedClassName, exact: Boolean, name: String): List<SourceMethod> {
        val roots = classesByExactName(receiver.value)?.takeIf { exact }
            ?: classesBySimpleName(receiver.simpleName.value)
        return roots.flatMap { signatures.getOrPut(it) { collect(it) }[name].orEmpty() }
    }

    private fun collect(root: ClassNode): Map<String, List<SourceMethod>> {
        val owner = Symbol.ofClass(root.name).id
        val chain = sourceHierarchy(owner) { id ->
            val node = if (id == owner) root else classesByExactName(Symbol(id).ownerClassName)?.singleOrNull()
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
            val resolved = imports[base]
                ?: local.takeIf { classesByExactName(it) != null }
                ?: defaultTypes[base]
                ?: base
            return resolved + name.removePrefix(base)
        }

        override val methods = type.methods.zip(declared)
    }
}
