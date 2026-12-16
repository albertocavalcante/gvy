// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.semantics.native.displayName
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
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

/** `Owner.NAME`: the static member of the class the receiver names. An instance member is not read this way. */
private fun PropertyExpression.staticMember(): AnnotatedNode? {
    val owner = (objectExpression as? ClassExpression)?.type?.redirect() ?: return null
    val name = propertyAsString ?: return null
    return owner.getProperty(name)?.takeIf { it.isStatic } ?: owner.getField(name)?.takeIf { it.isStatic }
}

/**
 * The declaration as written, on one line: a property has no visibility of its own, a field shows its modifiers.
 * Initial values are left out; null for any other node.
 */
internal fun AnnotatedNode.declarationLine(): String? = when (this) {
    is PropertyNode -> listOfNotNull(
        "static".takeIf { isStatic },
        "final".takeIf { Modifier.isFinal(modifiers) },
        type.displayName(),
        name,
    ).joinToString(" ")
    is FieldNode -> SignatureFormatter.formatField(this, SignatureFormatter.Options(showDefaultValues = false))
    else -> null
}

/** This hover followed by the [declaration] of what it refers to; unchanged when it has no Markdown content. */
internal fun Hover.withDeclaration(declaration: String): Hover {
    val existing = contents.right?.value ?: return this
    val content = MarkupContent(MarkupKind.MARKDOWN, "$existing\n\n**Declaration**\n\n```groovy\n$declaration\n```")
    val described = this
    return Hover().apply {
        contents = Either.forRight(content)
        range = described.range
    }
}
