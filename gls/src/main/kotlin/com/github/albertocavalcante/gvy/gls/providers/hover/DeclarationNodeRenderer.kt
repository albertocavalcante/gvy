// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CodeFence
import com.github.albertocavalcante.gvy.gls.providers.hover.model.FooterMetadata
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.MAX_DOC_INHERITANCE_DEPTH
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SemanticNote
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.gls.services.reflectSafely
import com.github.albertocavalcante.gvy.semantics.native.AnnotationMetaInfo
import com.github.albertocavalcante.gvy.semantics.native.EvaluatedConstant
import com.github.albertocavalcante.gvy.semantics.native.StaticConstantEvaluator
import com.github.albertocavalcante.gvy.semantics.native.analyzeTypeHierarchy
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.isGroovyTrait
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import java.lang.reflect.Modifier

internal const val HOVER_SIGNATURE_MAX_LINE_LENGTH = 56

internal val HOVER_SIGNATURE_OPTIONS = SignatureFormatter.Options(
    maxLineLength = HOVER_SIGNATURE_MAX_LINE_LENGTH,
    omitDefaultPublic = true,
)

/** `ACC_ENUM`, the flag the compiler sets on the field of an enum constant. */
internal const val ENUM_CONSTANT_FLAG = 0x4000

/** `ACC_BRIDGE` (0x40) and `ACC_VARARGS` (0x80): they share their bits with `volatile` and `transient`. */
internal const val METHOD_SYNTHETIC_FLAG_BITS = Modifier.VOLATILE or Modifier.TRANSIENT

private val PRIMITIVE_TYPE_NAMES = setOf(
    "boolean",
    "byte",
    "char",
    "short",
    "int",
    "long",
    "float",
    "double",
)

/**
 * Renders declaration nodes (methods, classes, fields, properties, parameters) into structured [HoverModel] cards.
 */
internal object DeclarationNodeRenderer {

    fun renderMethodNode(node: MethodNode): HoverModel {
        val isConstructor = node is ConstructorNode
        val displayModifiers = node.modifiers and METHOD_SYNTHETIC_FLAG_BITS.inv()
        val provenance = ownerProvenance(node.declaringClass)
        val signature = SignatureFormatter.formatMethod(
            node,
            HOVER_SIGNATURE_OPTIONS,
            displayModifiers = displayModifiers,
        )
        return HoverModel(
            kind = if (isConstructor) HoverSymbolKind.CONSTRUCTOR else HoverSymbolKind.METHOD,
            provenance = provenance,
            signature = SignatureBlock(code = signature),
        )
    }

    fun renderClassNode(node: ClassNode, annotationMeta: AnnotationMetaInfo? = null): HoverModel {
        if (node.name == "void") {
            return HoverModel(
                kind = HoverSymbolKind.PRIMITIVE_TYPE,
                signature = SignatureBlock(code = "void"),
            )
        }
        if (node.name in PRIMITIVE_TYPE_NAMES) {
            return HoverModel(
                kind = HoverSymbolKind.PRIMITIVE_TYPE,
                provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("primitive", BadgeTone.TYPE_ACCENT))),
                signature = SignatureBlock(code = node.name),
            )
        }
        val kind = classifyClassNode(node)
        val provenance = node.packageName
            ?.takeIf { it.isNotBlank() }
            ?.let { ProvenanceHeader(container = it) }
        val memberSummary = formatMemberSummary(visibleMethods(node).size, visibleFields(node).size)
        val hierarchy = analyzeTypeHierarchy(node)
        val notes = buildList {
            if (kind == HoverSymbolKind.ANNOTATION_TYPE) {
                addAll(buildAnnotationMetaNotes(annotationMeta))
            }
            if (hierarchy.traits.isNotEmpty()) {
                add(SemanticNote("Traits", hierarchy.traits.joinToString(", ") { CodeFence.inlineCode(it) }))
            }
            if (hierarchy.notableInterfaces.isNotEmpty()) {
                add(
                    SemanticNote(
                        "Notable",
                        hierarchy.notableInterfaces.joinToString(", ") { CodeFence.inlineCode(it) },
                    ),
                )
            }
        }
        return HoverModel(
            kind = kind,
            provenance = provenance,
            signature = SignatureBlock(code = SignatureFormatter.formatClass(node, HOVER_SIGNATURE_OPTIONS)),
            semanticNotes = notes,
            footer = memberSummary?.let { FooterMetadata(memberSummary = it) },
        )
    }

    fun renderFieldNode(node: FieldNode, loadBinaryClass: ((String) -> Class<*>?)? = null): HoverModel {
        val isEnumConstant = (node.modifiers and ENUM_CONSTANT_FLAG) != 0
        val evaluated = if (!isEnumConstant) evaluateFieldConstant(node, loadBinaryClass) else null
        val code = when {
            isEnumConstant -> "${node.type.displayName()} ${node.name}"
            evaluated != null -> {
                val base = SignatureFormatter.formatField(node, HOVER_SIGNATURE_OPTIONS.copy(showDefaultValues = false))
                "$base = ${evaluated.displayText}"
            }
            else -> SignatureFormatter.formatField(node, HOVER_SIGNATURE_OPTIONS)
        }
        return HoverModel(
            kind = if (isEnumConstant) HoverSymbolKind.ENUM_CONSTANT else HoverSymbolKind.FIELD,
            provenance = (node.declaringClass ?: node.owner)?.ownerContainerName()?.let {
                ProvenanceHeader(container = it)
            },
            signature = SignatureBlock(code = code),
        )
    }

    fun renderPropertyNode(node: PropertyNode, loadBinaryClass: ((String) -> Class<*>?)? = null): HoverModel {
        val base = listOfNotNull(
            "static".takeIf { node.isStatic },
            "final".takeIf { Modifier.isFinal(node.modifiers) },
            node.type.displayName(),
            node.name,
        ).joinToString(" ")
        val evaluated = StaticConstantEvaluator.evaluateProperty(node)
            ?: node.field?.let { evaluateFieldConstant(it, loadBinaryClass) }
        val code = if (evaluated != null) "$base = ${evaluated.displayText}" else base
        return HoverModel(
            kind = HoverSymbolKind.PROPERTY,
            provenance = node.declaringClass?.ownerContainerName()?.let { ProvenanceHeader(container = it) },
            signature = SignatureBlock(code = code),
        )
    }

    fun renderParameter(node: Parameter, inferredType: String? = null): HoverModel {
        if (node.isDynamicTyped && inferredType != null) {
            return HoverModel(
                kind = HoverSymbolKind.PARAMETER,
                provenance = ProvenanceHeader(
                    container = "parameter",
                    tags = listOf(ProvenanceTag("inferred", BadgeTone.TYPE_ACCENT)),
                ),
                signature = SignatureBlock(code = "$inferredType ${node.name}"),
            )
        }
        val provenance = if (node.isDynamicTyped) {
            ProvenanceHeader(
                container = "parameter",
                tags = listOf(ProvenanceTag("dynamic", BadgeTone.WARNING)),
            )
        } else {
            null
        }
        return HoverModel(
            kind = HoverSymbolKind.PARAMETER,
            provenance = provenance,
            signature = SignatureBlock(code = SignatureFormatter.formatParameter(node, HOVER_SIGNATURE_OPTIONS)),
        )
    }
}

internal fun evaluateFieldConstant(
    field: FieldNode,
    loadBinaryClass: ((String) -> Class<*>?)? = null,
): EvaluatedConstant? {
    val direct = StaticConstantEvaluator.evaluateField(field)
    if (direct != null) return direct
    val owner = (field.declaringClass ?: field.owner)?.redirect()
    val canReadBinary = field.isStatic &&
        field.isFinal &&
        (field.modifiers and ENUM_CONSTANT_FLAG) == 0 &&
        owner != null &&
        !owner.isPrimaryClassNode
    return if (canReadBinary) {
        reflectSafely({ "evaluating binary constant ${owner.name}.${field.name}" }, null) {
            val decompiled = loadBinaryClass?.invoke(owner.name)?.let(ClassFileClassNodes::readDecompiled)
                ?: ClassFileClassNodes.readDecompiled(owner.name)
            decompiled?.getDeclaredField(field.name)?.let(StaticConstantEvaluator::evaluateField)
        }
    } else {
        null
    }
}

internal fun ClassNode.ownerContainerName(): String? {
    if (isScript) return null
    val simple = displayName().takeUnless { '$' in it } ?: return null
    val pkg = packageName?.takeIf { it.isNotBlank() }
    return if (pkg != null) "$pkg.$simple" else simple
}

private fun ownerProvenance(owner: ClassNode?): ProvenanceHeader? = when {
    owner == null -> null
    owner.isScript -> ProvenanceHeader(tags = listOf(ProvenanceTag("script", BadgeTone.MUTED)))
    else -> owner.ownerContainerName()?.let { ProvenanceHeader(container = it) }
}

private fun classifyClassNode(node: ClassNode): HoverSymbolKind = when {
    node.isAnnotationDefinition -> HoverSymbolKind.ANNOTATION_TYPE
    node.isEnum -> HoverSymbolKind.ENUM
    node.isGroovyTrait() -> HoverSymbolKind.TRAIT
    node.isInterface -> HoverSymbolKind.INTERFACE
    else -> HoverSymbolKind.CLASS
}

private fun visibleMethods(node: ClassNode): List<MethodNode> = if (node.lineNumber > 0) {
    node.methods.filter { it.lineNumber > 0 }
} else {
    node.methods.filterNot { it.isSynthetic }
}

private fun visibleFields(node: ClassNode): List<FieldNode> = if (node.lineNumber > 0) {
    node.fields.filter { it.lineNumber > 0 }
} else {
    node.fields.filterNot { it.isSynthetic }
}

private fun formatMemberSummary(methodCount: Int, fieldCount: Int): String? {
    val parts = listOfNotNull(
        formatCount(methodCount, "method", "methods"),
        formatCount(fieldCount, "field", "fields"),
    )
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun formatCount(count: Int, singular: String, plural: String): String? = when (count) {
    0 -> null
    1 -> "1 $singular"
    else -> "$count $plural"
}

internal data class OverriddenMethodCandidate(val owner: ClassNode, val method: MethodNode?)

internal fun isConstructorDeclaration(method: MethodNode): Boolean = method is ConstructorNode

/**
 * Traverses overridden declarations for [method] in superclass-first, then interfaces/traits order.
 * Cycle-guarded by qualified type name and bounded to [maxDepth] hops.
 */
internal fun overriddenMethodCandidates(
    method: MethodNode,
    maxDepth: Int = MAX_DOC_INHERITANCE_DEPTH,
    classLookup: (String) -> ClassNode? = { null },
): List<OverriddenMethodCandidate> {
    if (!isOverridableMethod(method)) return emptyList()
    val startOwner = method.declaringClass?.redirect() ?: return emptyList()
    val visited = hashSetOf(startOwner.name)
    val results = mutableListOf<OverriddenMethodCandidate>()
    // Depth-indexed buckets guarantee every interface is visited at its exact shortest depth <= maxDepth.
    val interfaceBuckets = Array(maxDepth + 1) { mutableListOf<ClassNode>() }

    if (maxDepth >= 1) {
        interfaceBuckets[1].addAll(startOwner.interfaces.orEmpty())
    }
    collectSuperclassCandidates(startOwner, method, maxDepth, classLookup, visited, interfaceBuckets, results)
    collectInterfaceCandidates(method, maxDepth, classLookup, visited, interfaceBuckets, results)
    return results
}

private val SYNTHETIC_METHOD_NAMES = setOf("<init>", "<clinit>")

private fun isOverridableMethod(method: MethodNode): Boolean =
    method !is ConstructorNode && !method.isStatic && method.name !in SYNTHETIC_METHOD_NAMES

@Suppress("LongParameterList")
private fun collectSuperclassCandidates(
    startOwner: ClassNode,
    method: MethodNode,
    maxDepth: Int,
    classLookup: (String) -> ClassNode?,
    visited: MutableSet<String>,
    interfaceBuckets: Array<MutableList<ClassNode>>,
    results: MutableList<OverriddenMethodCandidate>,
) {
    var current: ClassNode? = startOwner.superClass
    var superDepth = 1
    while (current != null && superDepth <= maxDepth) {
        val resolved = resolveHierarchyClass(current, classLookup)
        if (!visited.add(resolved.name)) break
        matchOverriddenOnOwner(resolved, method)?.let(results::add)
        if (superDepth + 1 <= maxDepth) {
            interfaceBuckets[superDepth + 1].addAll(resolved.interfaces.orEmpty())
        }
        current = if (resolved.name == "java.lang.Object") null else resolved.superClass
        superDepth++
    }
}

@Suppress("LongParameterList")
private fun collectInterfaceCandidates(
    method: MethodNode,
    maxDepth: Int,
    classLookup: (String) -> ClassNode?,
    visited: MutableSet<String>,
    interfaceBuckets: Array<MutableList<ClassNode>>,
    results: MutableList<OverriddenMethodCandidate>,
) {
    for (depth in 1..maxDepth) {
        val nextDepth = depth + 1
        for (iface in interfaceBuckets[depth]) {
            val resolved = resolveHierarchyClass(iface, classLookup)
            if (!visited.add(resolved.name)) continue
            matchOverriddenOnOwner(resolved, method)?.let(results::add)
            if (nextDepth <= maxDepth) interfaceBuckets[nextDepth].addAll(resolved.interfaces.orEmpty())
        }
    }
}

private fun resolveHierarchyClass(node: ClassNode, classLookup: (String) -> ClassNode?): ClassNode {
    val redirected = node.redirect()
    return if (!redirected.isPrimaryClassNode && redirected.methods.isEmpty()) {
        classLookup(redirected.name) ?: redirected
    } else {
        redirected
    }
}

private fun matchOverriddenOnOwner(owner: ClassNode, method: MethodNode): OverriddenMethodCandidate? {
    val childPackage = method.declaringClass?.redirect()?.packageName.orEmpty()
    val samePackage = owner.packageName.orEmpty() == childPackage
    val compatible = owner.getDeclaredMethods(method.name).orEmpty().filter { candidate ->
        val visible = !candidate.isPrivate && (candidate.isPublic || candidate.isProtected || samePackage)
        !candidate.isStatic &&
            visible &&
            candidate.parameters.size == method.parameters.size &&
            parametersCompatibleForOverride(candidate, method)
    }
    if (compatible.isNotEmpty()) {
        val expectedTypes = method.parameters.map { it.type.redirect().name }
        val exact = compatible.firstOrNull { candidate ->
            candidate.parameters.map { it.type.redirect().name } == expectedTypes
        }
        return OverriddenMethodCandidate(owner, exact ?: compatible.first())
    }
    return if (!owner.isPrimaryClassNode && owner.methods.isEmpty()) {
        OverriddenMethodCandidate(owner, null)
    } else {
        null
    }
}

private fun parametersCompatibleForOverride(candidate: MethodNode, child: MethodNode): Boolean =
    candidate.parameters.indices.all { index ->
        val p = candidate.parameters[index]
        val c = child.parameters[index]
        // Dynamic `def` parameters erase to java.lang.Object and do not match unrelated concrete overloads.
        val genericMatch = p.type.isGenericsPlaceHolder || c.type.isGenericsPlaceHolder
        genericMatch || p.type.redirect().name == c.type.redirect().name
    }
