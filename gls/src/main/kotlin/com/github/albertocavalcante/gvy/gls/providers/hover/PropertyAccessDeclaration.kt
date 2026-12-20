// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.enclosingClass
import com.github.albertocavalcante.groovyparser.ast.findFieldSafe
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.semantics.native.displayName
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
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
    return owner.getProperty(name)?.takeIf { it.isStatic } ?: owner.findFieldSafe(name)?.takeIf { it.isStatic }
}

/**
 * The declaration as written, on one line: a property has no visibility of its own, a field shows its modifiers and
 * an enum constant only its type and name. Initial values are left out; null for any other node.
 */
internal fun AnnotatedNode.declarationLine(): String? = when (this) {
    is PropertyNode -> listOfNotNull(
        "static".takeIf { isStatic },
        "final".takeIf { Modifier.isFinal(modifiers) },
        type.displayName(),
        name,
    ).joinToString(" ")
    is FieldNode -> fieldDeclarationLine()
    else -> null
}

private fun FieldNode.fieldDeclarationLine(): String = if ((modifiers and ENUM_CONSTANT) != 0) {
    "${type.displayName()} $name"
} else {
    SignatureFormatter.formatField(this, SignatureFormatter.Options(showDefaultValues = false))
}

/** `ACC_ENUM`, the flag the compiler sets on the field of an enum constant. */
private const val ENUM_CONSTANT = 0x4000

/**
 * The hover for a resolved [declaration]: the declaration, then its [documentation] (Markdown, may be blank), then
 * a rule and this hover's own syntax summary. Unchanged when it has no Markdown content.
 */
internal fun Hover.ledBy(declaration: String, documentation: String): Hover {
    val syntax = contents.right?.value ?: return this
    val described = this
    val content = leadWithDeclaration(declaration, documentation, syntax)
    return Hover().apply {
        contents = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, content))
        range = described.range
    }
}

/**
 * [syntax] led by the [declaration] it describes (a fenced block) and its [documentation] (Markdown, may be blank),
 * with a rule between them. The blank line before the rule keeps it from turning the text above into a heading.
 */
internal fun leadWithDeclaration(declaration: String, documentation: String, syntax: String): String = buildString {
    append("```groovy\n").append(declaration).append("\n```")
    if (documentation.isNotBlank()) append("\n\n").append(documentation)
    append("\n\n---\n\n").append(syntax)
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
