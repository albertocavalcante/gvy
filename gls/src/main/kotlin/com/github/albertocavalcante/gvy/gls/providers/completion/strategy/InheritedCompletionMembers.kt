// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion.strategy

import com.github.albertocavalcante.gvy.gls.dsl.completion.MethodSignatureKey
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import com.github.albertocavalcante.gvy.semantics.db.ImplementationDocument
import com.github.albertocavalcante.gvy.semantics.db.ImplementationMethodSignatures
import com.github.albertocavalcante.gvy.semantics.db.Symbol
import com.github.albertocavalcante.gvy.semantics.db.SymbolKind
import com.github.albertocavalcante.gvy.semantics.workspace.MemberInfo
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemLabelDetails
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.TypeVariable

private val QUALIFIED_NAME = Regex("""(?:[\w$]+[./])+([\w$]+)""")
private val reflectionLogger = KotlinLogging.logger {}

internal val INDEXED_MEMBER_KINDS = setOf(SymbolKind.METHOD, SymbolKind.FIELD, SymbolKind.PROPERTY)

/** A method suggestion with display parameters and an exact, qualified de-duplication identity. */
internal data class MethodCandidate(
    val name: String,
    val returnType: String,
    val parameters: List<CandidateParameter>,
    val doc: String?,
)

/** [identity] is the qualified erased type; [display] is what the user sees and inserts. */
internal data class CandidateParameter(val identity: String, val display: String)

/** `java.util.Map<java.lang.String,int[]>` becomes `Map<String,int[]>`; `java.util.Map$Entry` becomes `Entry`. */
internal fun simpleTypeName(type: String): String =
    QUALIFIED_NAME.replace(type.trim()) { it.groupValues[1].substringAfterLast('$') }

/** A typed sibling the [bridge] forwards to: same name and arity, each parameter assignable to the bridge's. */
private fun Method.bridgedBy(bridge: Method): Boolean =
    parameterTypes.indices.all { bridge.parameterTypes[it].isAssignableFrom(parameterTypes[it]) }

private val reflectedInstanceMethodsCache = object : ClassValue<List<Method>>() {
    override fun computeValue(type: Class<*>): List<Method> = try {
        val instance = type.methods.filter {
            Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers)
        }
        // A generic bridge (`compareTo(Object)` beside `compareTo(Date)`) is the same member under its erasure.
        // A visibility bridge (StringBuilder.length() over its package-private base) is the only copy: keep it.
        // Group non-bridge methods by (name, parameterCount) so bridge filtering stays linear in method count.
        val typedBySignature = instance
            .filterNot { it.isBridge }
            .groupBy { it.name to it.parameterCount }
        instance.filterNot { bridge ->
            bridge.isBridge &&
                typedBySignature[bridge.name to bridge.parameterCount].orEmpty().any { it.bridgedBy(bridge) }
        }
    } catch (error: LinkageError) {
        reflectionLogger.debug(error) { "Incomplete classpath methods for ${type.name}" }
        emptyList()
    } catch (error: SecurityException) {
        reflectionLogger.debug(error) { "Cannot reflect completion methods for ${type.name}" }
        emptyList()
    }
}

internal fun reflectedInstanceMethods(type: Class<*>): List<Method> = reflectedInstanceMethodsCache.get(type)

/** Fields and exact method candidates that [owner] declares itself in its indexed [document]. */
internal fun indexedDocumentMembers(
    document: ImplementationDocument,
    owner: String,
    staticOnly: Boolean,
): Pair<List<MemberInfo>, List<MethodCandidate>> {
    // Every indexed member here is inherited, so private declarations are not reachable.
    val exact by lazy { ImplementationMethodSignatures.parameterTypesBySymbol(document, owner) }
    val privateAlternatives by lazy { ImplementationMethodSignatures.privateParameterTypesBySymbol(document, owner) }
    val staticMembers = if (staticOnly) {
        ImplementationMethodSignatures.accessibleStaticMembers(
            document,
            owner,
        )
    } else {
        null
    }
    val members = document.document.symbols.filter {
        it.owner == owner && it.kind in INDEXED_MEMBER_KINDS
    }.map { MemberInfo(it.name, it.kind, it.type, it.symbol, it.symbol) }.distinctBy { it.symbolId }
    val methods = members.filter { it.kind == SymbolKind.METHOD }.flatMap { member ->
        val alternatives = if (staticMembers != null) {
            staticMembers.methods[member.symbolId].orEmpty()
        } else {
            exact[member.symbolId]?.filterNot { it in privateAlternatives[member.symbolId].orEmpty() }
                ?: listOf(member.signature?.let { Symbol(it).parameterTypes }.orEmpty())
        }
        alternatives.map { types ->
            MethodCandidate(
                name = member.name,
                returnType = member.type?.let(SemanticTypeFormatter::formatForCompletion) ?: "def",
                parameters = types.map { CandidateParameter(it, simpleTypeName(it)) },
                doc = "Method: ${member.name}(${types.joinToString(", ")})",
            )
        }
    }
    return members.filter {
        it.kind != SymbolKind.METHOD && (staticMembers == null || it.name in staticMembers.fields)
    } to methods
}

/** What one ancestor contributes. Its superclass is walked before its interfaces, as in the held walk. */
internal class InheritedStep(
    val methods: List<MethodCandidate> = emptyList(),
    val members: List<MemberInfo> = emptyList(),
    val genericOverrides: Lazy<Set<Pair<String, List<String>>>>? = null,
    val covered: Set<String> = emptySet(),
    val parents: Parents = Parents(),
    val binary: Boolean = false,
)

/** The superclass, walked next, and the interfaces, walked after everything already queued. */
internal data class Parents(val superclass: String? = null, val interfaces: List<String> = emptyList())

/**
 * A held class reached through the index uses its buffer declarations, never the published copy.
 * Symbols and qualified facts of an indexed class come from the same captured document.
 */
internal fun inheritedStep(
    name: String,
    held: LocalCompletionMembers,
    index: WorkspaceSymbolIndex,
    staticOnly: Boolean,
): InheritedStep {
    held.lookup(name, inherited = true)?.let { buffer ->
        return InheritedStep(
            methods = buffer.methods,
            members = buffer.fields,
            genericOverrides = buffer.genericOverrides,
            covered = buffer.visited,
            parents = Parents(
                buffer.externalSuperclass,
                buffer.externalTypes - setOfNotNull(buffer.externalSuperclass),
            ),
        )
    }
    val owner = Symbol.ofClass(name).id
    val document = index.findImplementationDocument(owner)
        ?: return InheritedStep(
            members = if (staticOnly) {
                emptyList()
            } else {
                index.getAllMembers(QualifiedClassName(name).toInternal().value, includeInherited = true)
            },
            binary = true,
        )
    val (fields, methods) = indexedDocumentMembers(document, owner, staticOnly)
    val parents = ImplementationMethodSignatures.supertypes(document, owner)
    return InheritedStep(
        methods = methods,
        members = fields,
        genericOverrides = lazy { ImplementationMethodSignatures.genericOverrides(document, owner) },
        parents = Parents(
            parents?.superclass?.let { Symbol(it).ownerClassName },
            parents?.interfaces.orEmpty().map { Symbol(it).ownerClassName },
        ),
    )
}

/** Binary ancestors for classpath reflection, and the reflected methods source overrides generically. */
internal class InheritedWalk(
    val binaryTypes: List<String>,
    val genericOverrides: List<Lazy<Set<Pair<String, List<String>>>>>,
)

/** Only a method whose declaring type is generic can be a generic override's erased twin. */
internal fun Method.isGenericInstantiation(): Boolean = genericParameterTypes.any { it is TypeVariable<*> }

/**
 * Methods whose simple display collides (for example `choose(Date)` from `java.util` and `java.sql`)
 * get the qualified parameter list as a label hint so the user can tell them apart.
 */
internal fun List<CompletionItem>.withPackageHints(): List<CompletionItem> {
    val collisions = filter { it.data is MethodSignatureKey }
        .groupBy { it.label to it.detail }
        .values.filter { group -> group.map { it.data }.distinct().size > 1 }
    collisions.flatten().forEach { item ->
        val signature = (item.data as MethodSignatureKey).signature
        item.labelDetails = CompletionItemLabelDetails().apply { description = signature.replace(",", ", ") }
    }
    return this
}
