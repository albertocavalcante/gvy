// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.indexing

import com.github.albertocavalcante.gvy.semantics.db.DeclarationIndexSnapshot
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.gvy.semantics.db.ImplementationDocument
import com.github.albertocavalcante.gvy.semantics.db.ImplementationFacts
import com.github.albertocavalcante.gvy.semantics.db.ImplementationQuery
import com.github.albertocavalcante.gvy.semantics.db.IndexedDefinition
import com.github.albertocavalcante.gvy.semantics.db.IndexedOccurrence
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocument
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentSnapshot
import com.github.albertocavalcante.gvy.semantics.db.Symbol
import com.github.albertocavalcante.gvy.semantics.db.SymbolInfo
import com.github.albertocavalcante.gvy.semantics.db.SymbolKind
import com.github.albertocavalcante.gvy.semantics.workspace.MemberInfo
import com.github.albertocavalcante.gvy.semantics.workspace.MemberLookup
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.lang.ref.WeakReference
import java.net.URI
import java.util.Collections

/**
 * Workspace-wide symbol index that aggregates semantic information from all files.
 * Provides fast lookup for symbols, references, class hierarchy, and member resolution.
 *
 * This index delegates to [GroovySemanticDB] for underlying storage and keeps no state of its own, so it is
 * thread-safe exactly as the database is.
 *
 * Workspace-wide reads leave out [shadowed] documents: listed copies that a buffer open under another spelling
 * stands for (#1446), so a file answers once, from the buffer. Reads of one named document are not filtered.
 *
 * @property semanticDb The underlying semantic database storing per-file information
 */
@Suppress("TooManyFunctions") // Index facade keeps lookup and publication APIs together.
class WorkspaceSymbolIndex(
    private val semanticDb: GroovySemanticDB,
    private val shadowed: () -> Set<URI> = { emptySet() },
) : MemberLookup {

    /**
     * Captures a detached member view. [hiddenUris] is copied but is not coordinated with DB publication;
     * request owners must capture and validate document/workspace identities separately. The first capture after
     * a DB mutation copies declaration indexes; later captures reuse them, while each call copies [hiddenUris].
     */
    fun captureMembers(hiddenUris: Set<URI>): MemberLookup = FrozenWorkspaceMemberLookup(
        semanticDb.snapshotDeclarations(),
        Collections.unmodifiableSet(hiddenUris.toSet()),
    )

    /**
     * Captures a member lookup with an O(1) database-only retirement check. The supplied shadow set is copied,
     * but this check does not validate the shadows, editor buffers, workspace, classpath, or result publication.
     */
    internal fun captureMemberSnapshot(hiddenUris: Set<URI>): CapturedWorkspaceMembers {
        val snapshot = semanticDb.snapshotDeclarations()
        val lookup = FrozenWorkspaceMemberLookup(snapshot, Collections.unmodifiableSet(hiddenUris.toSet()))
        val database = WeakReference(semanticDb)
        return CapturedWorkspaceMembers(lookup) { database.get()?.isCurrentDeclarationSnapshot(snapshot) == true }
    }

    /** The definition of [symbolId] in a document not [shadowed]: the database's first one when none is. */
    private fun definition(symbolId: String): Pair<URI, SymbolInfo>? {
        val hidden = shadowed()
        return if (hidden.isEmpty()) {
            semanticDb.findSymbolDefinition(symbolId)
        } else {
            semanticDb.findAllSymbolDefinitions(symbolId).firstOrNull { it.first !in hidden }
        }
    }

    /**
     * Get the semantic document for a URI.
     *
     * @param uri The document URI
     * @return The semantic document, or null if not found
     */
    fun getDocument(uri: URI): SemanticDocument? = semanticDb.getDocument(uri)

    /** Import bindings, raw Groovy ranges and source text captured together. */
    fun getDocumentSnapshot(uri: URI): SemanticDocumentSnapshot? = semanticDb.getDocumentSnapshot(uri)

    /**
     * Find a symbol by its unique ID.
     *
     * @param symbolId The symbol ID in SemanticDB format (e.g., "com/example/MyClass#")
     * @return The symbol information, or null if not found
     */
    fun findSymbol(symbolId: String): SymbolInfo? = definition(symbolId)?.second

    /**
     * Find the definition location of a symbol.
     *
     * @param symbolId The symbol ID in SemanticDB format
     * @return The LSP Location of the definition, or null if not found
     */
    fun findDefinition(symbolId: String): Location? {
        val (uri, symbolInfo) = definition(symbolId) ?: return null
        return Location(uri.toString(), rangeToLspRange(symbolInfo.range))
    }

    /** Definition symbol with the exact source text used to build its range. */
    fun findDefinitionSnapshot(symbolId: String): IndexedDefinition? =
        semanticDb.findSymbolDefinitionSnapshot(symbolId, shadowed())

    /**
     * Find all references to a symbol across the workspace.
     * Includes the definition occurrence.
     *
     * @param symbolId The symbol ID in SemanticDB format
     * @return List of all locations where this symbol is used
     */
    fun findReferences(symbolId: String): List<Location> {
        val hidden = shadowed()
        val occurrences = semanticDb.findAllOccurrences(symbolId).filter { it.first !in hidden }
        return occurrences.map { (uri, occurrence) ->
            Location(uri.toString(), rangeToLspRange(occurrence.range))
        }
    }

    /** Reference occurrences with the exact source text used to build their ranges. */
    fun findReferenceSnapshots(symbolId: String): List<IndexedOccurrence> {
        val hidden = shadowed()
        return semanticDb.findOccurrenceSnapshots(symbolId).filter { it.uri !in hidden }
    }

    /** One snapshot per matching document; callers can reuse its source index for every occurrence. */
    fun findReferenceDocuments(symbolId: String): Map<URI, SemanticDocumentSnapshot> {
        val hidden = shadowed()
        return semanticDb.findReferenceDocuments(symbolId).filterKeys { it !in hidden }
    }

    /** Hierarchy, source and semantic ranges from one atomic database read. */
    val implementationSnapshot: Map<URI, ImplementationDocument> get() {
        val hidden = shadowed()
        val snapshot = semanticDb.implementationSnapshot
        return if (hidden.isEmpty()) snapshot else snapshot.filterKeys { it !in hidden }
    }

    /** Pre-indexed implementation view over one atomic database read, excluding shadowed disk copies. */
    fun implementationIndex(): ImplementationQuery.Index = semanticDb.implementationIndex(shadowed())

    /** The single visible indexed document defining [symbolId], without copying the rest of the workspace. */
    fun findImplementationDocument(symbolId: String): ImplementationDocument? =
        semanticDb.findImplementationDocument(symbolId, shadowed())

    /** Direct edges use internal names and can name a parent outside this workspace. */
    fun getSuperclass(classFqn: String): String? =
        semanticDb.snapshotDeclarations().parents(Symbol.ofInternalName(classFqn).id, shadowed())
            ?.superclass?.let { Symbol(it).owner }

    fun getInterfaces(classFqn: String): List<String> =
        semanticDb.snapshotDeclarations().parents(Symbol.ofInternalName(classFqn).id, shadowed())
            ?.interfaces.orEmpty().map { Symbol(it).owner }

    /** Follow one captured chain up to and including the first parent without a visible source declaration. */
    fun getInheritanceChain(classFqn: String): List<String> {
        val snapshot = semanticDb.snapshotDeclarations()
        val hidden = shadowed()
        val owner = Symbol.ofInternalName(classFqn).id
        val visited = mutableSetOf(owner)
        return generateSequence(owner) { snapshot.parents(it, hidden)?.superclass }
            .drop(1).takeWhile(visited::add).map { Symbol(it).owner }.toList()
    }

    /** Direct field lookup. Use [getAllMembers] for inherited declarations. */
    override fun findField(classFqn: String, fieldName: String): MemberInfo? {
        // Look for field in the class
        val classSymbol = Symbol.ofInternalName(classFqn)
        val fieldSymbolId = Symbol.ofField(classSymbol, fieldName).id

        val field = findSymbol(fieldSymbolId)
        if (field != null) {
            return MemberInfo(
                name = field.name,
                kind = field.kind,
                type = field.type,
                signature = null,
                symbolId = field.symbol,
            )
        }

        return null
    }

    /** As with [findMethods], only search the requested owner. */
    override fun findMethod(classFqn: String, methodName: String, arity: Int?): MemberInfo? =
        findMethods(classFqn, methodName, arity).firstOrNull()

    /** Every overload of [methodName] with [arity] parameters (any arity when null), direct members only. */
    override fun findMethods(classFqn: String, methodName: String, arity: Int?): List<MemberInfo> =
        directMembers(classFqn)
            .filter { it.kind == SymbolKind.METHOD && it.name == methodName }
            .filter { arity == null || Symbol(it.symbol).arity == arity }
            .map { it.toMemberInfo() }

    override val version: Long get() = semanticDb.version

    /** The symbols owned by the class, from the owner index; empty for a class the workspace does not define. */
    private fun directMembers(classFqn: String): List<SymbolInfo> {
        val classSymbolId = Symbol.ofInternalName(classFqn).id
        findSymbol(classSymbolId) ?: return emptyList() // an unknown class has no members
        val hidden = shadowed()
        return semanticDb.findMembers(classSymbolId).filter { it.first !in hidden }.map { it.second }
    }

    /** Workspace declarations only. Classpath and open-buffer precedence belong to the caller. */
    override fun getAllMembers(classFqn: String, includeInherited: Boolean): List<MemberInfo> =
        semanticDb.classMembers(Symbol.ofInternalName(classFqn).id, shadowed(), includeInherited).asMembers()

    /**
     * Update a document in the index.
     * This delegates to the underlying SemanticDB and clears relevant caches.
     *
     * @param uri The document URI
     * @param doc The semantic document
     * Use the source-text overload to support precise workspace reference locations.
     */
    fun updateDocument(uri: URI, doc: SemanticDocument) = updateDocument(uri, doc, sourceText = null)

    /** Stores the exact text represented by the semantic document's ranges. */
    fun updateDocument(uri: URI, doc: SemanticDocument, sourceText: String?) =
        updateDocument(uri, doc, sourceText, ImplementationFacts.empty)

    /** Updates hierarchy facts atomically with their semantic document and compiled source. */
    fun updateDocument(
        uri: URI,
        doc: SemanticDocument,
        sourceText: String?,
        implementations: ImplementationFacts.Snapshot,
    ) {
        semanticDb.updateDocument(uri, doc, sourceText, implementations)
    }

    /** Drops every document in O(1): the database swaps in an empty graph under its write lock (#1342). */
    fun clear() {
        semanticDb.clear()
    }

    /**
     * Remove a document from the index.
     * This delegates to the underlying SemanticDB.
     *
     * @param uri The document URI
     */
    fun removeDocument(uri: URI) {
        semanticDb.removeDocument(uri)
    }

    /**
     * Extract the fully qualified class name from a symbol ID.
     *
     * Examples:
     * - "com/example/MyClass#" -> "com/example/MyClass"
     * - "com/example/MyClass#myMethod()." -> "com/example/MyClass"
     * - "com/example/MyClass#myField." -> "com/example/MyClass"
     *
     * @param symbolId The symbol ID
     * @return The class FQN
     */
    fun extractClassFqn(symbolId: String): String = Symbol(symbolId).owner
}

/** Retains a queryable view without owning the database; retirement does not invalidate the detached lookup. */
internal class CapturedWorkspaceMembers(val lookup: MemberLookup, private val databaseCurrent: () -> Boolean) {
    fun isDatabaseCurrent(): Boolean = databaseCurrent()
}

private class FrozenWorkspaceMemberLookup(
    private val snapshot: DeclarationIndexSnapshot,
    private val hidden: Set<URI>,
) : MemberLookup {
    override val version: Long get() = snapshot.version

    private fun definition(id: String): SymbolInfo? =
        snapshot.findDefinitions(id).firstOrNull { it.first !in hidden }?.second

    private fun directMembers(classFqn: String): List<SymbolInfo> {
        val owner = Symbol.ofInternalName(classFqn).id
        if (definition(owner) == null) return emptyList()
        return snapshot.findMembers(owner).filter { it.first !in hidden }.map { it.second }
    }

    override fun findField(classFqn: String, fieldName: String): MemberInfo? =
        definition(Symbol.ofField(Symbol.ofInternalName(classFqn), fieldName).id)?.let { field ->
            MemberInfo(field.name, field.kind, field.type, null, field.symbol)
        }

    override fun findMethod(classFqn: String, methodName: String, arity: Int?): MemberInfo? =
        findMethods(classFqn, methodName, arity).firstOrNull()

    override fun findMethods(classFqn: String, methodName: String, arity: Int?): List<MemberInfo> =
        directMembers(classFqn).filter { it.kind == SymbolKind.METHOD && it.name == methodName }
            .filter { arity == null || Symbol(it.symbol).arity == arity }.map { it.toMemberInfo() }

    override fun getAllMembers(classFqn: String, includeInherited: Boolean): List<MemberInfo> =
        snapshot.classMembers(Symbol.ofInternalName(classFqn).id, hidden, includeInherited).asMembers()
}

private fun List<SymbolInfo>.asMembers(): List<MemberInfo> =
    filter { it.kind == SymbolKind.FIELD || it.kind == SymbolKind.METHOD || it.kind == SymbolKind.PROPERTY }
        .map { it.toMemberInfo() }

private fun SymbolInfo.toMemberInfo() = MemberInfo(
    name = name,
    kind = kind,
    type = type,
    signature = if (kind == SymbolKind.METHOD) symbol else null,
    symbolId = symbol,
)

/**
 * Convert a semantic Range to an LSP Range.
 */
private fun rangeToLspRange(range: com.github.albertocavalcante.gvy.semantics.db.Range): Range = Range(
    Position(range.startLine, range.startColumn),
    Position(range.endLine, range.endColumn),
)
