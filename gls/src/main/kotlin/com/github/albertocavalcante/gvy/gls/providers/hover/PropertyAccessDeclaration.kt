// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.enclosingClass
import com.github.albertocavalcante.groovyparser.ast.findFieldSafe
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.semantics.native.StaticConstantEvaluator
import com.github.albertocavalcante.gvy.semantics.native.displayName
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.lang.reflect.Modifier

/**
 * The property or field that [access] reads, when the class of its receiver is known; null otherwise, and null when
 * the lookup fails (a class read from the classpath can throw linkage errors when its members are listed).
 */
internal fun propertyDeclaration(
    access: PropertyExpression,
    model: GroovyAstModel?,
    symbols: SymbolTable?,
): AnnotatedNode? = runCatching {
    val resolved = if (model != null && symbols != null) access.resolveToDefinition(model, symbols) else null
    when (val declared = resolved ?: access.staticMember()) {
        is PropertyNode -> declared
        // The lookup can land on the private field behind a property; the property is what the source declares.
        is FieldNode -> declared.declaringClass?.getProperty(declared.name) ?: declared
        else -> null
    }
}.getOrNull()

/**
 * Builds one unified [HoverModel] for a [PropertyExpression] whose target [declared] resolved to a
 * [PropertyNode] or [FieldNode] (including enum constants), preserving safe/spread access tags.
 */
internal fun buildResolvedPropertyHoverModel(
    access: PropertyExpression,
    declared: AnnotatedNode,
    loadBinaryClass: ((String) -> Class<*>?)? = null,
): HoverModel {
    val isEnumConstant = declared is FieldNode && (declared.modifiers and ENUM_CONSTANT_FLAG) != 0
    val kind = when {
        isEnumConstant -> HoverSymbolKind.ENUM_CONSTANT
        declared is FieldNode -> HoverSymbolKind.FIELD
        else -> HoverSymbolKind.PROPERTY
    }
    val owner = when (declared) {
        is PropertyNode -> declared.declaringClass
        is FieldNode -> declared.declaringClass ?: declared.owner
        else -> null
    }
    val safeNavigation = access.isSafe && !access.isSpreadSafe
    val tags = listOfNotNull(
        ProvenanceTag("safe (?.)", BadgeTone.MUTED).takeIf { safeNavigation },
        ProvenanceTag("spread (*.)", BadgeTone.MUTED).takeIf { access.isSpreadSafe },
    ).take(ProvenanceHeader.MAX_PROVENANCE_TAGS)
    val container = owner?.ownerContainerName()
    val provenance = if (container != null || tags.isNotEmpty()) {
        ProvenanceHeader(container = container, tags = tags)
    } else {
        null
    }
    return HoverModel(
        kind = kind,
        provenance = provenance,
        signature = SignatureBlock(code = declared.declarationLine(loadBinaryClass) ?: access.displayArgument()),
    )
}

/** `Owner.NAME`: the static member of the class the receiver names. An instance member is not read this way. */
private fun PropertyExpression.staticMember(): AnnotatedNode? {
    val owner = (objectExpression as? ClassExpression)?.type?.redirect() ?: return null
    val name = propertyAsString ?: return null
    return owner.getProperty(name)?.takeIf { it.isStatic } ?: owner.findFieldSafe(name)?.takeIf { it.isStatic }
}

/**
 * The declaration as written, on one line: a property has no visibility of its own, a field shows its minimal
 * modifiers and an enum constant only its type and name. Initial values are left out; null for any other node.
 */
internal fun AnnotatedNode.declarationLine(loadBinaryClass: ((String) -> Class<*>?)? = null): String? = when (this) {
    is PropertyNode -> {
        val base = listOfNotNull(
            "static".takeIf { isStatic },
            "final".takeIf { Modifier.isFinal(modifiers) },
            type.displayName(),
            name,
        ).joinToString(" ")
        val evaluated = StaticConstantEvaluator.evaluateProperty(this)
            ?: field?.let { evaluateFieldConstant(it, loadBinaryClass) }
        if (evaluated != null) "$base = ${evaluated.displayText}" else base
    }
    is FieldNode -> fieldDeclarationLine(loadBinaryClass)
    else -> null
}

private fun FieldNode.fieldDeclarationLine(loadBinaryClass: ((String) -> Class<*>?)?): String =
    if ((modifiers and ENUM_CONSTANT_FLAG) != 0) {
        "${type.displayName()} $name"
    } else {
        val base = SignatureFormatter.formatField(this, HOVER_SIGNATURE_OPTIONS.copy(showDefaultValues = false))
        val evaluated = evaluateFieldConstant(this, loadBinaryClass)
        if (evaluated != null) "$base = ${evaluated.displayText}" else base
    }

/**
 * The name of the class that encloses [access] when its receiver is `this`; null for any other receiver, when the
 * class cannot be found, and for an anonymous or generated class, whose name says nothing a reader wrote.
 */
internal fun thisReceiverType(access: PropertyExpression, model: GroovyAstModel?): String? {
    val receiver = access.objectExpression as? VariableExpression
    if (receiver == null || !receiver.isThisExpression || model == null) return null
    return access.enclosingClass(model)?.displayName()?.takeUnless { '$' in it }
}
