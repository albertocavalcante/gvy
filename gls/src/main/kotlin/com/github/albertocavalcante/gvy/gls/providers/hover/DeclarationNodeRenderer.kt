// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.FooterMetadata
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.semantics.native.displayName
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

    fun renderClassNode(node: ClassNode): HoverModel {
        val kind = classifyClassNode(node)
        val provenance = node.packageName
            ?.takeIf { it.isNotBlank() }
            ?.let { ProvenanceHeader(container = it) }
        val memberSummary = formatMemberSummary(visibleMethods(node).size, visibleFields(node).size)
        return HoverModel(
            kind = kind,
            provenance = provenance,
            signature = SignatureBlock(code = SignatureFormatter.formatClass(node, HOVER_SIGNATURE_OPTIONS)),
            footer = memberSummary?.let { FooterMetadata(memberSummary = it) },
        )
    }

    fun renderFieldNode(node: FieldNode): HoverModel {
        val isEnumConstant = (node.modifiers and ENUM_CONSTANT_FLAG) != 0
        val code = if (isEnumConstant) {
            "${node.type.displayName()} ${node.name}"
        } else {
            SignatureFormatter.formatField(node, HOVER_SIGNATURE_OPTIONS)
        }
        return HoverModel(
            kind = if (isEnumConstant) HoverSymbolKind.ENUM_CONSTANT else HoverSymbolKind.FIELD,
            provenance = (node.declaringClass ?: node.owner)?.ownerContainerName()?.let {
                ProvenanceHeader(container = it)
            },
            signature = SignatureBlock(code = code),
        )
    }

    fun renderPropertyNode(node: PropertyNode): HoverModel {
        val code = listOfNotNull(
            "static".takeIf { node.isStatic },
            "final".takeIf { Modifier.isFinal(node.modifiers) },
            node.type.displayName(),
            node.name,
        ).joinToString(" ")
        return HoverModel(
            kind = HoverSymbolKind.PROPERTY,
            provenance = node.declaringClass?.ownerContainerName()?.let { ProvenanceHeader(container = it) },
            signature = SignatureBlock(code = code),
        )
    }

    fun renderParameter(node: Parameter): HoverModel {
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
    node.isTraitNode() -> HoverSymbolKind.TRAIT
    node.isInterface -> HoverSymbolKind.INTERFACE
    else -> HoverSymbolKind.CLASS
}

private fun ClassNode.isTraitNode(): Boolean = annotations.any { annotation ->
    val name = annotation.classNode.name
    name == "groovy.transform.Trait" || annotation.classNode.nameWithoutPackage == "Trait"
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
