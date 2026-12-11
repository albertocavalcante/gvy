// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.metadata

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest

private val logger = KotlinLogging.logger {}

/** Canonical facts snapshot inputs at construction, copy and deserialization boundaries. */
@Serializable(with = TypedCatalogue.Serializer::class)
class TypedCatalogue(
    schemaMajor: Int = 1,
    symbols: List<TypedSymbol> = emptyList(),
    unresolvedOverrides: List<TypedSymbol> = emptyList(),
) {
    private val state = State(
        schemaMajor = schemaMajor,
        symbols = symbols.immutableSnapshot(),
        unresolvedOverrides = unresolvedOverrides.immutableSnapshot(),
    )

    init {
        require(state.schemaMajor == 1) { "Unsupported typed metadata major version: $schemaMajor" }
        require(
            state.symbols.all { it.id.isNotBlank() } &&
                state.symbols.map { it.id }.distinct().size == state.symbols.size,
        ) {
            "Typed metadata IDs must be non-empty and unique"
        }
    }

    val schemaMajor: Int get() = state.schemaMajor
    val symbols: List<TypedSymbol> get() = state.symbols
    val unresolvedOverrides: List<TypedSymbol> get() = state.unresolvedOverrides

    fun copy(
        schemaMajor: Int = this.schemaMajor,
        symbols: List<TypedSymbol> = this.symbols,
        unresolvedOverrides: List<TypedSymbol> = this.unresolvedOverrides,
    ): TypedCatalogue = TypedCatalogue(
        schemaMajor = schemaMajor,
        symbols = symbols,
        unresolvedOverrides = unresolvedOverrides,
    )

    override fun equals(other: Any?): Boolean = other is TypedCatalogue && state == other.state

    override fun hashCode(): Int = state.hashCode()

    override fun toString(): String = "TypedCatalogue" + state.toString().removePrefix("State")

    fun candidates(kind: SymbolKind, name: String): List<TypedSymbol> = symbols.filter {
        it.kind == kind && (it.name == name || name in it.aliases)
    }

    fun unique(kind: SymbolKind, name: String): TypedSymbol? = candidates(kind, name).singleOrNull()

    /**
     * Ingest separately keyed legacy map entries in caller-provided stable order. Allocation IDs are
     * local to this set: adding or removing an anonymous entry can change a collision suffix.
     */
    internal fun withLegacyMapEntries(entries: List<TypedSymbol>): TypedCatalogue {
        if (entries.isEmpty()) return this
        val composer = CatalogueComposer(symbols)
        entries.forEach { entry ->
            if (composer.named(entry.kind, entry.name).none { it.sameCanonicalFacts(entry) }) composer.append(entry)
        }
        return copy(symbols = composer.result())
    }

    /** Apply fallback authority only to the accompanying legacy view, not independent contributions. */
    fun withLegacyFallbacks(fallbacks: List<TypedSymbol>): TypedCatalogue {
        if (fallbacks.isEmpty()) return this
        val composer = CatalogueComposer(symbols)
        fallbacks.forEach { fallback ->
            val named = composer.named(fallback.kind, fallback.name)
            val owner = fallback.ownerPlugin
            val matchingOwner = if (owner == null || fallback.ownerEvidence == OwnerEvidence.UNKNOWN) {
                0
            } else {
                named.count {
                    it.ownerPlugin == owner && it.contexts == fallback.contexts &&
                        it.ownerEvidence != OwnerEvidence.UNKNOWN
                }
            }
            val represented = named.any { it.sameCanonicalFacts(fallback) || it.representsLegacyFallback(fallback) } ||
                composer.replaced(fallback)
            if (!represented && matchingOwner != 1) composer.append(fallback)
        }
        return copy(symbols = composer.result())
    }

    /**
     * Compatible legacy facts can enrich one known-owner legacy record, and a legacy record without
     * owner evidence enriches the sole evidenced legacy record of its namespace (or adopts the owner
     * of an evidenced contribution). An unattributed legacy record never joins an explicit typed
     * record; like two unattributed records or conflicting owners, they remain separate candidates.
     * Contributions apply in order, so a third record sees the result of joining the first two.
     */
    internal fun withLegacyContributions(contributions: List<TypedSymbol>): TypedCatalogue {
        if (contributions.isEmpty()) return this
        val composer = CatalogueComposer(symbols)
        contributions.forEach(composer::contribute)
        return copy(symbols = composer.result())
    }

    /** Overrides replace an explicit target or the sole candidate in their namespace; ambiguity is retained. */
    fun withOverrides(overrides: List<TypedSymbol>): TypedCatalogue = overrides.fold(this) { current, override ->
        val matching = if (override.replacesId != null) {
            current.symbols.filter { it.id == override.replacesId && it.kind == override.kind }
        } else {
            current.symbols.filter { it.kind == override.kind && it.name == override.name }
        }
        val target = matching.singleOrNull()
        val ownerConflicts = target != null && override.ownerPlugin != null &&
            override.ownerPlugin != target.ownerPlugin
        val idConflicts = current.symbols.any { it.id == override.id && it !== target }
        if (idConflicts) {
            logger.info { "Typed override '${override.id}' collides with an existing ID; left unresolved" }
            current.copy(unresolvedOverrides = current.unresolvedOverrides + override)
        } else if (target != null && !ownerConflicts) {
            val replacement = override.copy(
                ownerPlugin = target.ownerPlugin,
                ownerEvidence = target.ownerEvidence,
                replacementLineage = (
                    target.replacementLineage + listOfNotNull(target.lineageEntry())
                    ).distinct(),
                contributors = target.contributors + target.provenance + override.provenance + override.contributors,
            )
            current.copy(symbols = current.symbols.map { if (it === target) replacement else it })
        } else if (matching.isEmpty() && override.replacesId == null) {
            current.insertUnmatchedOverride(override)
        } else {
            logger.info { "Typed override '${override.id}' has no unique compatible target; left unresolved" }
            current.copy(unresolvedOverrides = current.unresolvedOverrides + override)
        }
    }

    private fun insertUnmatchedOverride(override: TypedSymbol): TypedCatalogue {
        val declaredOwner = override.provenance.legacyPlugin
        val inserted = if (override.ownerPlugin == null && declaredOwner != null) {
            override.copy(ownerPlugin = declaredOwner, ownerEvidence = OwnerEvidence.USER_DECLARED)
        } else {
            override
        }
        return copy(symbols = symbols + inserted)
    }

    /**
     * Legacy JSON overrides patch only fields actually supplied. The historical plugin string is
     * recorded as input evidence; it is not treated as the owner of an existing target.
     */
    internal fun withLegacyOverrides(overrides: Map<String, JenkinsStepMetadata>): TypedCatalogue =
        overrides.entries.fold(this) { current, (name, patch) ->
            val matches = current.symbols.filter { it.kind == SymbolKind.EXECUTABLE_STEP && it.name == name }
            val contribution = MetadataProvenance(SourceKind.USER_OVERRIDE, legacyPlugin = patch.plugin)
            val target = matches.singleOrNull()
            when {
                target != null -> current.patchLegacyTarget(target, patch, contribution)

                matches.isEmpty() -> {
                    val symbol = patch.toTypedSymbol().copy(provenance = contribution)
                    if (current.symbols.any { it.id == symbol.id }) {
                        if (current.unresolvedOverrides.any { it.id == symbol.id }) {
                            current
                        } else {
                            logger.info { "Jenkins override '$name' collides with an existing ID; left unresolved" }
                            current.copy(unresolvedOverrides = current.unresolvedOverrides + symbol)
                        }
                    } else {
                        current.copy(
                            symbols = current.symbols + symbol.copy(
                                ownerPlugin = patch.plugin,
                                ownerEvidence = OwnerEvidence.USER_DECLARED,
                            ),
                        )
                    }
                }
                else -> {
                    val unresolved = patch.toTypedSymbol().copy(provenance = contribution)
                    if (current.unresolvedOverrides.any { it.id == unresolved.id }) {
                        current
                    } else {
                        logger.info { "Jenkins override '$name' matches ${matches.size} candidates; left unresolved" }
                        current.copy(unresolvedOverrides = current.unresolvedOverrides + unresolved)
                    }
                }
            }
        }

    private fun patchLegacyTarget(
        target: TypedSymbol,
        patch: JenkinsStepMetadata,
        contribution: MetadataProvenance,
    ): TypedCatalogue {
        val owner = target.ownerPlugin
        if (owner != null && patch.plugin != owner) {
            logger.info {
                "Jenkins override '${target.name}' declares plugin '${patch.plugin}'; owner stays '$owner' " +
                    "and the declared plugin is recorded as a contribution"
            }
        }
        val parameters = target.parameters.associateBy { it.name }.toMutableMap()
        patch.parameters.forEach { (key, input) ->
            val previous = parameters[key]
            parameters[key] = input.patchParameter(key, previous)
        }
        val updated = target.copy(
            parameters = parameters.values.toList(),
            documentation = if (patch.documentationSpecified) patch.documentation else target.documentation,
            contributors = if (contribution in target.contributors) {
                target.contributors
            } else {
                target.contributors + contribution
            },
        )
        val replacement = if (updated == target) {
            updated
        } else {
            updated.copy(
                replacementLineage = (target.replacementLineage + listOfNotNull(target.lineageEntry())).distinct(),
            )
        }
        return copy(symbols = symbols.map { if (it.id == target.id) replacement else it })
    }

    private fun StepParameter.patchParameter(key: String, previous: TypedParameter?): TypedParameter = TypedParameter(
        name = key,
        type = type,
        requiredness = if (requiredSpecified) {
            when (required) {
                true -> Requiredness.REQUIRED
                false -> Requiredness.OPTIONAL
                null -> Requiredness.UNKNOWN
            }
        } else {
            previous?.requiredness ?: Requiredness.UNKNOWN
        },
        defaultValue = if (defaultSpecified) default else previous?.defaultValue,
        validValues = previous?.validValues,
        documentation = if (documentationSpecified) documentation else previous?.documentation,
    )

    /** Storage is private; decoded values must pass through the public snapshot constructor. */
    @Serializable
    @SerialName("com.github.albertocavalcante.gvy.jenkins.metadata.TypedCatalogue")
    private data class State(
        val schemaMajor: Int = 1,
        val symbols: List<TypedSymbol> = emptyList(),
        val unresolvedOverrides: List<TypedSymbol> = emptyList(),
    )

    object Serializer : KSerializer<TypedCatalogue> {
        private val delegate = State.serializer()
        override val descriptor = delegate.descriptor

        override fun serialize(encoder: Encoder, value: TypedCatalogue) = delegate.serialize(encoder, value.state)

        override fun deserialize(decoder: Decoder): TypedCatalogue {
            val decoded = delegate.deserialize(decoder)
            return TypedCatalogue(
                schemaMajor = decoded.schemaMajor,
                symbols = decoded.symbols,
                unresolvedOverrides = decoded.unresolvedOverrides,
            )
        }
    }
}

/** Compare stable ingestion identity and facts, ignoring only merge-local ID rewrites. */
internal fun TypedSymbol.sameCanonicalFacts(other: TypedSymbol): Boolean {
    val namespace = sourceNamespace ?: return false
    val declaration = sourceId ?: id
    if (namespace != other.sourceNamespace || declaration != (other.sourceId ?: other.id) || kind != other.kind) {
        return false
    }
    return copy(id = declaration, sourceId = null) == other.copy(id = declaration, sourceId = null)
}

private fun TypedSymbol.lineageEntry(): ReplacementLineage? = sourceNamespace?.let { namespace ->
    ReplacementLineage(namespace, sourceId ?: id, canonicalFactsDigest())
}

private fun TypedSymbol.canonicalFactsDigest(): String {
    val declaration = sourceId ?: id
    val normalized = copy(id = declaration, sourceId = null)
    val json = Json.encodeToJsonElement(TypedSymbol.serializer(), normalized).sortedJson()
    val bytes = MessageDigest.getInstance("SHA-256").digest(json.toString().encodeToByteArray())
    return bytes.joinToString("") { "%02x".format(it.toUByte().toInt()) }
}

private fun JsonElement.sortedJson(): JsonElement = when (this) {
    is JsonObject -> JsonObject(entries.sortedBy { it.key }.associate { it.key to it.value.sortedJson() })
    is JsonArray -> JsonArray(map { it.sortedJson() })
    else -> this
}

/** Explicit catalogue authority or exact repeated adaptation of an accompanying legacy view. */
private fun TypedSymbol.representsLegacyFallback(fallback: TypedSymbol): Boolean {
    if (!fallback.legacyDerived || fallback.sourceNamespace != null) return false
    val declaration = sourceId ?: id
    val sameDeclaration = declaration == (fallback.sourceId ?: fallback.id) &&
        kind == fallback.kind && name == fallback.name
    val sameScope = sameDeclaration && contexts == fallback.contexts && ownerPlugin == fallback.ownerPlugin &&
        sourceNamespace == null
    if (!sameScope) return false
    if (!legacyDerived) return true
    return copy(id = declaration, sourceId = null) == fallback.copy(id = declaration, sourceId = null)
}

/**
 * Mutable working copy for one composition pass. IDs and (kind, name) lookups stay indexed, and a
 * replacement fingerprint is computed only when some entry records replacement lineage, so
 * composing n contributions stays near linear instead of re-copying and re-hashing per entry.
 */
private class CatalogueComposer(initial: List<TypedSymbol>) {
    private val symbols = ArrayList(initial)
    private val indexById = HashMap<String, Int>()
    private val byName = HashMap<Pair<SymbolKind, String>, MutableList<Int>>()
    private val lineageHolders = LinkedHashSet<Int>()

    init {
        symbols.indices.forEach(::index)
    }

    fun result(): List<TypedSymbol> = symbols

    fun named(kind: SymbolKind, name: String): List<TypedSymbol> = byName[kind to name].orEmpty().map { symbols[it] }

    /** True when an entry replaced exactly this source declaration and facts. */
    fun replaced(incoming: TypedSymbol): Boolean {
        if (lineageHolders.isEmpty()) return false
        val lineage = incoming.lineageEntry() ?: return false
        return lineageHolders.any { lineage in symbols[it].replacementLineage }
    }

    fun append(candidate: TypedSymbol) {
        symbols += disambiguate(candidate, replacingId = null)
        index(symbols.lastIndex)
    }

    fun contribute(incoming: TypedSymbol) {
        val named = named(incoming.kind, incoming.name)
        val target = knownOwnerTarget(named, incoming) ?: evidencedOwnerTarget(named, incoming)
        if (named.any { it.sameCanonicalFacts(incoming) } || replaced(incoming)) return
        when {
            target == null -> append(incoming)
            target.legacyDerived && incoming.legacyDerived -> replace(target, target.mergeLegacyContribution(incoming))
            target.legacyDerived -> replace(target, disambiguate(incoming, replacingId = target.id))
            incoming.legacyDerived -> Unit
            else -> append(incoming)
        }
    }

    private fun replace(target: TypedSymbol, replacement: TypedSymbol) {
        val position = checkNotNull(indexById[target.id])
        unindex(position)
        symbols[position] = replacement
        index(position)
        // Keep each name's positions in catalogue order.
        byName[replacement.kind to replacement.name]?.sort()
    }

    private fun disambiguate(candidate: TypedSymbol, replacingId: String?): TypedSymbol {
        fun occupied(id: String) = id != replacingId && id in indexById
        if (!occupied(candidate.id)) return candidate
        var sourceIndex = 1
        var id = "${candidate.id}:source:$sourceIndex"
        while (occupied(id)) {
            sourceIndex += 1
            id = "${candidate.id}:source:$sourceIndex"
        }
        return candidate.copy(id = id, sourceId = candidate.sourceId ?: candidate.id)
    }

    private fun index(position: Int) {
        val symbol = symbols[position]
        indexById[symbol.id] = position
        byName.getOrPut(symbol.kind to symbol.name) { mutableListOf() } += position
        if (symbol.replacementLineage.isNotEmpty()) lineageHolders += position
    }

    private fun unindex(position: Int) {
        val symbol = symbols[position]
        indexById.remove(symbol.id)
        byName[symbol.kind to symbol.name]?.remove(position)
        lineageHolders -= position
    }

    private fun knownOwnerTarget(named: List<TypedSymbol>, incoming: TypedSymbol): TypedSymbol? {
        if (!incoming.hasOwnerEvidence()) return null
        return named.filter {
            it.contexts == incoming.contexts && it.ownerPlugin == incoming.ownerPlugin && it.hasOwnerEvidence()
        }.singleOrNull()
    }

    /**
     * Legacy maps are keyed by name, so a legacy record without owner evidence describes the same
     * step as the sole legacy record of its namespace that has owner evidence, in either order.
     */
    private fun evidencedOwnerTarget(named: List<TypedSymbol>, incoming: TypedSymbol): TypedSymbol? {
        if (!incoming.legacyDerived) return null
        val sameNamespace = named.filter { it.legacyDerived && it.contexts == incoming.contexts }
        return sameNamespace.singleOrNull()?.takeIf { it.hasOwnerEvidence() != incoming.hasOwnerEvidence() }
    }
}

private fun TypedSymbol.mergeLegacyContribution(incoming: TypedSymbol): TypedSymbol {
    val params = parameters.associateBy { it.name }.toMutableMap()
    incoming.parameters.forEach { params[it.name] = it }
    // Only evidence establishes ownership; an unattributed record never replaces it.
    val owner = if (hasOwnerEvidence()) this else incoming
    return copy(
        ownerPlugin = owner.ownerPlugin,
        ownerEvidence = owner.ownerEvidence,
        parameters = params.values.toList(),
        positional = incoming.positional.ifEmpty { positional },
        returnType = incoming.returnType ?: returnType,
        documentation = incoming.documentation ?: documentation,
        contributors = contributors + incoming.provenance + incoming.contributors,
    )
}

private fun TypedSymbol.hasOwnerEvidence(): Boolean = ownerPlugin != null && ownerEvidence != OwnerEvidence.UNKNOWN
