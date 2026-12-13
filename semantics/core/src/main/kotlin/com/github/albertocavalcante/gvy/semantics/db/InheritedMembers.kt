// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.db

import java.net.URI

/** The same override rules apply to detached index symbols and request-local compiler declarations. */
internal interface MethodOwner<T> {
    val type: ImplementationType
    val methods: List<Pair<ImplementationMethod, T>>
    val parents: SourceSupertypes get() = SourceSupertypes(type.superclass, type.interfaces)
}

/** Only source-owned declarations. No compiler, document text, occurrences or binary hierarchy is retained. */
internal class MemberClass(override val type: ImplementationType, symbols: List<SymbolInfo>) : MethodOwner<SymbolInfo> {
    val fields = symbols.filter { it.kind == SymbolKind.FIELD || it.kind == SymbolKind.PROPERTY }
    override val methods = run {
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
        val chain = sourceHierarchy(owner) { id ->
            definitions(id).singleOrNull { it.first !in hidden }?.let { source(it.first, id) }
        }
        val fields = mutableSetOf<String>()
        val result = direct.toMutableList()
        InheritedLookup(
            owner,
            chain,
            onMethod = { symbol, _ -> result.add(symbol) },
            onFields = { id, samePackage ->
                val entry = chain.getValue(id)
                if (id != owner) result.addAll(entry.visibleFields(fields, samePackage))
                // Private declarations still hide their ancestors, including property backing fields.
                entry.fields.mapTo(fields) { it.name }
            },
        ).collect()
        return result
    }

    private fun MemberClass.visibleFields(hidden: Set<String>, samePackage: Boolean): List<SymbolInfo> =
        fields.filter { field ->
            val access = type.fields[field.kind to field.name]
            access != null && field.name !in hidden && (samePackage || !access.packageOnly)
        }
}

/** Class chain first, then interfaces. Missing or ambiguous declarations prove no parent edges. */
internal fun <T : MethodOwner<*>> sourceHierarchy(owner: String, lookup: (String) -> T?): Map<String, T> = buildMap {
    val pending = ArrayDeque(listOf(owner))
    val visited = mutableSetOf<String>()
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (visited.add(id)) {
            lookup(id)?.let { entry ->
                put(id, entry)
                entry.parents.superclass?.let(pending::addFirst)
                entry.parents.interfaces.forEach(pending::addLast)
            }
        }
    }
}

/** Select class and trait implementations before ordinary interface declarations. */
internal class InheritedLookup<T>(
    private val owner: String,
    private val chain: Map<String, MethodOwner<T>>,
    private val onMethod: (T, List<ImplementationTypeReference>) -> Unit,
    private val onFields: (String, Boolean) -> Unit = { _, _ -> },
) {
    private val bindings = ImplementationBindings(chain.mapValues { it.value.type }, owner)
    private val methods = mutableSetOf<Pair<String, List<ImplementationTypeReference>>>()
    private val visitedInterfaces = mutableSetOf<String>()

    fun collect() {
        val ownerPackage = owner.substringBeforeLast('/', "")
        var samePackage = true
        for ((id, entry) in chain) {
            if (entry.type.isInterface) continue
            // Package visibility cannot be regained by returning to the original package further up the chain.
            samePackage = samePackage && id.substringBeforeLast('/', "") == ownerPackage
            onFields(id, samePackage)
            addMethods(id, entry, samePackage)
            addTraits(entry)
        }
        for (id in orderedInterfaces()) {
            val entry = chain.getValue(id)
            onFields(id, false)
            addMethods(id, entry, false)
        }
    }

    /** Groovy mixes traits in declaration order. Search from the last applied trait back to its parents. */
    private fun addTraits(entry: MethodOwner<T>) {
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

    private fun addMethods(id: String, entry: MethodOwner<T>, samePackage: Boolean, concreteOnly: Boolean = false) {
        for ((method, symbol) in entry.methods) {
            val hidden = method.isPrivate || (entry.type.isInterface && method.isStatic) ||
                (method.packageOnly && !samePackage) || (concreteOnly && method.isAbstract)
            if (hidden) continue
            bindings.parameters(id, method)?.let { parameters ->
                if (methods.add(method.name to parameters) && id != owner) onMethod(symbol, parameters)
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
