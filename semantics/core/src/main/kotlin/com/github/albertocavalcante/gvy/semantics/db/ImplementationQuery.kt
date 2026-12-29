// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.db

import java.net.URI

/** Pure implementation lookup over one detached workspace snapshot. */
object ImplementationQuery {
    private data class ClassDefinition(val uri: URI, val declaration: ImplementationClass)
    private data class MethodDefinition(val owner: String, val method: ImplementationMethod)

    internal class Work {
        var superclassSteps: Long = 0
        var bindingEdges: Long = 0
    }

    internal fun measuredFind(
        documents: Map<URI, ImplementationDocument>,
        origin: URI,
        occurrence: SymbolOccurrence,
    ): Pair<List<ImplementationLocation>, Work> {
        val work = Work()
        return Index(documents).find(origin, occurrence, work) to work
    }

    fun index(documents: Map<URI, ImplementationDocument>): Index = Index(documents)

    fun find(
        documents: Map<URI, ImplementationDocument>,
        origin: URI,
        occurrence: SymbolOccurrence,
    ): List<ImplementationLocation> = Index(documents).find(origin, occurrence)

    /**
     * Pre-indexed, immutable, thread-safe view over one implementation snapshot.
     * Reusing one [Index] across queries avoids rebuilding workspace hierarchy and method indexes on every request.
     */
    class Index internal constructor(val documents: Map<URI, ImplementationDocument>) {
        private val classes = documents.flatMap { (uri, doc) -> doc.classes.map { ClassDefinition(uri, it) } }
        private val definitions = classes.groupBy { it.declaration.symbol }
        private val classOrder = buildMap(definitions.size) {
            classes.forEachIndexed { order, definition ->
                putIfAbsent(definition.declaration.symbol, order)
            }
        }

        // Conflicting definitions are ambiguous; do not select whichever document happened to be visited first.
        private val hierarchy = documents.values.flatMap { it.hierarchy.entries }
            .groupBy({ it.key }, { it.value }).mapNotNull { (name, facts) ->
                facts.distinct().singleOrNull()?.let { name to it }
            }.toMap()
        private val children = hierarchy.flatMap { (name, type) -> type.parents().map { it to name } }
            .groupBy({ it.first }, { it.second })
        private val methodsBySymbol = buildMap<String, MutableList<MethodDefinition>> {
            hierarchy.forEach { (owner, type) ->
                type.methods.forEach { method ->
                    getOrPut(method.symbol) { mutableListOf() }.add(MethodDefinition(owner, method))
                }
            }
        }

        fun find(origin: URI, occurrence: SymbolOccurrence): List<ImplementationLocation> =
            find(origin, occurrence, work = null)

        internal fun find(origin: URI, occurrence: SymbolOccurrence, work: Work?): List<ImplementationLocation> {
            val type = hierarchy[occurrence.symbol]
            return when {
                type != null && (type.isInterface || type.isAbstract) -> classImplementations(origin, occurrence)
                type != null -> emptyList()
                else -> methodTarget(origin, occurrence)?.let { methodImplementations(it, work) }.orEmpty()
            }
        }

        private fun classImplementations(origin: URI, occurrence: SymbolOccurrence): List<ImplementationLocation> {
            val matchesDeclaration = occurrence.role != OccurrenceRole.DEFINITION ||
                definitions[occurrence.symbol].orEmpty().any {
                    it.uri == origin && it.declaration.range == occurrence.range
                }
            return if (matchesDeclaration) {
                concreteDescendants(occurrence.symbol).map {
                    ImplementationLocation(it.uri, it.declaration.range)
                }
            } else {
                emptyList()
            }
        }

        private fun methodTarget(origin: URI, occurrence: SymbolOccurrence): MethodDefinition? {
            val candidates = methodsBySymbol[occurrence.symbol].orEmpty()
            val targets = if (occurrence.role == OccurrenceRole.DEFINITION) {
                candidates.filter { (owner, method) ->
                    method.range == occurrence.range && definitions[owner]?.any { it.uri == origin } == true
                }
            } else {
                candidates
            }
            return targets.singleOrNull()?.takeIf { target ->
                !target.method.isStatic && !target.method.isPrivate &&
                    (target.method.isAbstract || hierarchy[target.owner]?.isInterface == true)
            }
        }

        private fun methodImplementations(target: MethodDefinition, work: Work?): List<ImplementationLocation> {
            val candidates = concreteDescendants(target.owner)
            val related = traverse(candidates.map { it.declaration.symbol }) { hierarchy[it]?.parents().orEmpty() }
            val generic = related.any { owner ->
                hierarchy[owner]?.methods.orEmpty().any {
                    it.name == target.method.name && it.parameterReferences.isNotEmpty()
                }
            }
            val resolved = mutableMapOf<String, MethodDefinition?>()
            val erased = MethodSignature(target)
            return candidates.mapNotNull { candidate ->
                val symbol = candidate.declaration.symbol
                val implementation = cachedMethod(symbol, erased, resolved, work, target.takeIf { generic })
                implementation?.let { method ->
                    val uri = definitions[method.owner]?.singleOrNull()?.uri
                    val range = method.method.range
                    if (uri != null && range != null) ImplementationLocation(uri, range) else null
                }
            }.distinct()
        }

        /** A class with no matching declaration or newly implemented interface inherits the parent's exact answer. */
        private fun cachedMethod(
            symbol: String,
            target: MethodSignature,
            resolved: MutableMap<String, MethodDefinition?>,
            work: Work?,
            generic: MethodDefinition? = null,
        ): MethodDefinition? {
            val inherited = mutableListOf<String>()
            val visited = mutableSetOf<String>()
            var current = symbol
            while (current !in resolved && visited.add(current)) {
                val type = hierarchy[current]
                val parent = type?.superclass
                val unchanged = if (generic == null) {
                    matchingMethods(current, target).isEmpty()
                } else {
                    inheritsGenericAnswer(type, parent, generic.method.name)
                }
                if (parent != null && type.interfaces.isEmpty() && unchanged) {
                    if (work != null) work.superclassSteps++
                    inherited.add(current)
                    current = parent
                } else {
                    val signature = generic?.let {
                        val bindings = ImplementationBindings(hierarchy, current) {
                            if (work != null) work.bindingEdges++
                        }
                        MethodSignature(it, bindings)
                    } ?: target
                    resolved[current] = implementationMethod(current, signature, work)
                }
            }
            val result = resolved[current]
            inherited.forEach { resolved[it] = result }
            return result
        }

        /** These edges add neither substitutions nor dispatch candidates, so the parent's viewpoint is identical. */
        private fun inheritsGenericAnswer(type: ImplementationType?, parent: String?, name: String): Boolean =
            type != null && type.parameterDefaults.isEmpty() &&
                hierarchy[parent]?.parameterDefaults?.isEmpty() == true &&
                type.parentArguments[parent].isNullOrEmpty() && type.methods.none { it.name == name }

        private fun concreteDescendants(symbol: String): List<ClassDefinition> {
            val reachable = traverse(children[symbol].orEmpty()) { children[it].orEmpty() }
            return reachable.mapNotNull { descendant ->
                if (descendant == symbol) return@mapNotNull null
                val candidate = definitions[descendant]?.singleOrNull() ?: return@mapNotNull null
                val type = hierarchy[descendant] ?: return@mapNotNull null
                if (!type.isInterface && !type.isAbstract) candidate else null
            }.sortedBy { classOrder.getValue(it.declaration.symbol) }
        }

        private fun implementationMethod(symbol: String, target: MethodSignature, work: Work?): MethodDefinition? {
            val chain = traverse(listOf(symbol)) {
                if (work != null) work.superclassSteps++
                listOfNotNull(hierarchy[it]?.superclass)
            }
            val classDeclaration = chain.firstNotNullOfOrNull { owner ->
                matchingMethods(owner, target).takeIf { it.isNotEmpty() }
            }
            return if (classDeclaration != null) {
                classDeclaration.singleOrNull()?.let { followBridge(it, target) }
            } else {
                interfaceDefault(chain, target)
            }
        }

        private fun interfaceDefault(chain: Set<String>, target: MethodSignature): MethodDefinition? {
            val interfaces = traverse(chain.flatMap { hierarchy[it]?.interfaces.orEmpty() }) {
                hierarchy[it]?.interfaces.orEmpty()
            }
            val declarations = interfaces.associateWith { matchingMethods(it, target) }.filterValues { it.isNotEmpty() }
            // A more-specific abstract declaration also masks a parent's default.
            val shadowed = traverse(declarations.keys.flatMap { hierarchy[it]?.interfaces.orEmpty() }) {
                hierarchy[it]?.interfaces.orEmpty()
            }
            val mostSpecific = declarations.filterKeys { it !in shadowed }.values.flatten()
            return mostSpecific.singleOrNull()?.let { followBridge(it, target) }
        }

        /** Groovy records the selected trait on its generated forwarder, so navigation need not guess trait order. */
        private fun followBridge(declaration: MethodDefinition, target: MethodSignature): MethodDefinition? {
            var current = declaration
            val visited = mutableSetOf<String>()
            while (current.method.bridgeOwner != null && visited.add(current.owner)) {
                val owner = checkNotNull(current.method.bridgeOwner)
                current = matchingMethods(owner, target).singleOrNull() ?: return null
            }
            return current.takeIf { it.method.bridgeOwner == null && it.method.isConcrete() }
        }

        private fun matchingMethods(owner: String, target: MethodSignature): List<MethodDefinition> =
            hierarchy[owner]?.methods.orEmpty().filter { target.matches(owner, it) }
                .map { MethodDefinition(owner, it) }
    }

    /** Each generic comparison uses the same concrete class context on both sides. */
    private class MethodSignature(
        private val target: MethodDefinition,
        private val bindings: ImplementationBindings? = null,
    ) {
        private val parameters = bindings?.parameters(target.owner, target.method)

        fun matches(owner: String, method: ImplementationMethod): Boolean = method.name == target.method.name &&
            if (bindings == null) {
                method.parameterTypes == target.method.parameterTypes
            } else {
                parameters != null && bindings.parameters(owner, method) == parameters
            }
    }

    private fun ImplementationType.parents(): List<String> = listOfNotNull(superclass) + interfaces

    private fun ImplementationMethod.isConcrete(): Boolean = !isAbstract && !isStatic && !isPrivate

    /** Both deep and cyclic hierarchies use bounded stack space. Insertion order preserves the superclass chain. */
    private fun traverse(start: Collection<String>, next: (String) -> Collection<String>): Set<String> {
        val visited = linkedSetOf<String>()
        val pending = ArrayDeque(start)
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (visited.add(name)) pending.addAll(next(name))
        }
        return visited
    }
}
