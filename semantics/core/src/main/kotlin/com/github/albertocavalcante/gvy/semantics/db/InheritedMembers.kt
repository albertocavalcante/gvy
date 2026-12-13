// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.db

import java.net.URI

/** Only source-owned declarations. No compiler, document text, occurrences or binary hierarchy is retained. */
internal class MemberClass(val type: ImplementationType, symbols: List<SymbolInfo>) {
    val parents = SourceSupertypes(type.superclass, type.interfaces)
    val fields = symbols.filter { it.kind == SymbolKind.FIELD || it.kind == SymbolKind.PROPERTY }
    val methods = run {
        // Simple symbol IDs can collide for overloads from different packages. Match the source range too.
        val declarations = symbols.filter { it.kind == SymbolKind.METHOD }.associateBy { it.symbol to it.range }
        type.methods.mapNotNull { method ->
            declarations[method.symbol to method.range]?.let { method to it }
        }
    }

    // Bindings pair type arguments with parameters by position. Ordinary map equality ignores that order.
    fun sameDeclarations(other: MemberClass?): Boolean =
        other != null && parents == other.parents && type.parentArguments == other.type.parentArguments &&
            type.parameterDefaults.toList() == other.type.parameterDefaults.toList() &&
            type.fields == other.type.fields && type.isTrait == other.type.isTrait &&
            type.isInterface == other.type.isInterface && signatures() == other.signatures()

    private fun signatures() = methods.mapTo(mutableSetOf()) { (method, _) -> method.copy(range = null) }
}

internal fun ImplementationFacts.Snapshot.memberClasses(doc: SemanticDocument): Map<String, MemberClass> {
    if (classes.isEmpty()) return emptyMap()
    val byOwner = doc.symbols.groupBy { it.owner }
    return buildMap {
        classes.forEach { source ->
            hierarchy[source.symbol]?.let { put(source.symbol, MemberClass(it, byOwner[source.symbol].orEmpty())) }
        }
    }
}

/** Live queries run under the database read lock. Frozen queries use the same walk over detached indexes. */
internal class MemberQuery(
    private val definitions: (String) -> List<Pair<URI, SymbolInfo>>,
    private val members: (String) -> List<Pair<URI, SymbolInfo>>,
    private val source: (URI, String) -> MemberClass?,
) {
    fun collect(owner: String, hidden: Set<URI>, includeInherited: Boolean): List<SymbolInfo> {
        if (definitions(owner).none { it.first !in hidden }) return emptyList()
        val direct = members(owner).filter { it.first !in hidden }.map { it.second }
        if (!includeInherited) return direct
        return direct + InheritedLookup(owner, hierarchy(owner, hidden)).collect()
    }

    /** Class chain first, then interfaces. Ambiguous definitions preserve direct results but prove no edges. */
    private fun hierarchy(owner: String, hidden: Set<URI>): Map<String, MemberClass> = buildMap {
        val pending = ArrayDeque(listOf(owner))
        val visited = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            val uri = definitions(id).singleOrNull { it.first !in hidden }?.first
            uri?.let { source(it, id) }?.let { entry ->
                put(id, entry)
                entry.parents.superclass?.let(pending::addFirst)
                entry.parents.interfaces.forEach(pending::addLast)
            }
        }
    }
}

/** Select class and trait implementations before ordinary interface declarations. */
private class InheritedLookup(private val owner: String, private val chain: Map<String, MemberClass>) {
    private val bindings = ImplementationBindings(chain.mapValues { it.value.type }, owner)
    private val fields = mutableSetOf<String>()
    private val methods = mutableSetOf<Pair<String, List<ImplementationTypeReference>>>()
    private val result = mutableListOf<SymbolInfo>()
    private val visitedInterfaces = mutableSetOf<String>()

    fun collect(): List<SymbolInfo> {
        val ownerPackage = owner.substringBeforeLast('/', "")
        var samePackage = true
        for ((id, entry) in chain) {
            if (entry.type.isInterface) continue
            // Package visibility cannot be regained by returning to the original package further up the chain.
            samePackage = samePackage && id.substringBeforeLast('/', "") == ownerPackage
            addFields(id, entry, samePackage)
            addMethods(id, entry, samePackage)
            addTraits(entry)
        }
        for (id in orderedInterfaces()) {
            val entry = chain.getValue(id)
            addFields(id, entry, false)
            addMethods(id, entry, false)
        }
        return result
    }

    /** Groovy mixes traits in declaration order. Search from the last applied trait back to its parents. */
    private fun addTraits(entry: MemberClass) {
        val pending = ArrayDeque(entry.parents.interfaces)
        while (pending.isNotEmpty()) {
            val id = pending.removeLast()
            val target = chain[id]
            if (target != null && visitedInterfaces.add(id)) {
                if (target.type.isTrait) addMethods(id, target, false, concreteOnly = true)
                // An ordinary interface can extend a trait without declaring any methods of its own.
                pending.addAll(target.parents.interfaces)
            }
        }
    }

    private fun addFields(id: String, entry: MemberClass, samePackage: Boolean) {
        if (id != owner) {
            for (field in entry.fields) {
                val access = entry.type.fields[field.kind to field.name] ?: continue
                if (field.name !in fields && (samePackage || !access.packageOnly)) result.add(field)
            }
        }
        // A private declaration still hides its ancestor. Process a property's backing field together with it.
        entry.fields.mapTo(fields) { it.name }
    }

    private fun addMethods(id: String, entry: MemberClass, samePackage: Boolean, concreteOnly: Boolean = false) {
        for ((method, symbol) in entry.methods) {
            val hidden = method.isPrivate || (entry.type.isInterface && method.isStatic) ||
                (method.packageOnly && !samePackage) || (concreteOnly && method.isAbstract)
            if (hidden) continue
            bindings.parameters(id, method)?.let { parameters ->
                if (methods.add(method.name to parameters) && id != owner) result.add(symbol)
            }
        }
    }

    /** A subinterface must contribute its covariant override before any of its parents, even in a diamond. */
    private fun orderedInterfaces(): List<String> {
        val interfaces = chain.filterValues { it.type.isInterface }
        val children = interfaces.values.flatMap { it.parents.interfaces }.groupingBy { it }.eachCount().toMutableMap()
        val pending = ArrayDeque(interfaces.keys.filterNot(children::containsKey))
        return buildList {
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                add(id)
                for (parent in interfaces.getValue(id).parents.interfaces) {
                    val remaining = children.getValue(parent) - 1
                    children[parent] = remaining
                    if (remaining == 0 && parent in interfaces) pending.add(parent)
                }
            }
        }
    }
}
