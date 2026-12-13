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
            type.fields == other.type.fields &&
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
        return direct + inherited(owner, hierarchy(owner, hidden))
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

    private fun inherited(owner: String, chain: Map<String, MemberClass>): List<SymbolInfo> = buildList {
        val bindings = ImplementationBindings(chain.mapValues { it.value.type }, owner)
        val fields = mutableSetOf<String>()
        val methods = mutableSetOf<Pair<String, List<ImplementationTypeReference>>>()
        for ((id, entry) in chain) {
            // A private declaration still hides its ancestor. Process a property's backing field together with it.
            if (id != owner) {
                addAll(entry.visibleFields(fields))
            }
            entry.fields.mapTo(fields) { it.name }
            for ((method, symbol) in entry.methods) {
                if (method.isPrivate || (entry.type.isInterface && method.isStatic)) continue
                bindings.parameters(id, method)?.let { parameters ->
                    if (methods.add(method.name to parameters) && id != owner) add(symbol)
                }
            }
        }
    }

    private fun MemberClass.visibleFields(hidden: Set<String>): List<SymbolInfo> = fields.filter {
        it.name !in hidden && (it.kind to it.name) in type.fields
    }
}
