// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovylsp.markdown.dsl.MarkdownBuilder
import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayType
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import java.lang.reflect.Modifier

/**
 * Renders declaration nodes (methods, classes, fields, properties, parameters) to markdown hover content.
 */
internal object DeclarationNodeRenderer {
    private const val MAX_DISPLAYED_ITEMS = 5

    fun MarkdownBuilder.renderMethodNode(node: MethodNode) {
        val isConstructor = node is ConstructorNode
        val details = listOfNotNull(
            ("Return Type" to (node.returnType?.displayName() ?: "def")).takeUnless { isConstructor },
            "Modifiers" to modifiersString(node),
            "Owner" to (node.declaringClass?.nameWithoutPackage ?: "unknown"),
        )
        section(if (isConstructor) "Constructor" else "Method") {
            code("groovy") { SignatureFormatter.formatMethod(node) }
            keyValue(details)
        }
    }

    fun MarkdownBuilder.renderClassNode(node: ClassNode) {
        val visibleMethods = visibleMethods(node)
        val visibleFields = visibleFields(node)
        section("Class") {
            code("groovy") { SignatureFormatter.formatClass(node) }

            if (visibleMethods.isNotEmpty()) {
                section("Methods") {
                    list(visibleMethods.take(MAX_DISPLAYED_ITEMS).map { "${it.name}(${parametersString(it)})" })
                    if (visibleMethods.size > MAX_DISPLAYED_ITEMS) {
                        text("... and ${visibleMethods.size - MAX_DISPLAYED_ITEMS} more")
                    }
                }
            }

            if (visibleFields.isNotEmpty()) {
                section("Fields") {
                    list(visibleFields.take(MAX_DISPLAYED_ITEMS).map { "${it.type.displayName()} ${it.name}" })
                    if (visibleFields.size > MAX_DISPLAYED_ITEMS) {
                        text("... and ${visibleFields.size - MAX_DISPLAYED_ITEMS} more")
                    }
                }
            }
        }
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

    fun MarkdownBuilder.renderFieldNode(node: FieldNode) {
        section("Field") {
            code("groovy") { SignatureFormatter.formatField(node) }
            keyValue(
                "Type" to node.type.displayName(),
                "Modifiers" to modifiersString(node),
                "Owner" to (node.declaringClass?.nameWithoutPackage ?: "unknown"),
            )
            node.initialExpression?.let {
                keyValue("Initial Value" to it.text)
            }
        }
    }

    fun MarkdownBuilder.renderPropertyNode(node: PropertyNode) {
        section("Property") {
            code("groovy") { "${node.type.displayName()} ${node.name}" }
            keyValue(
                "Type" to node.type.displayName(),
                "Modifiers" to modifiersString(node),
                "Owner" to (node.declaringClass?.nameWithoutPackage ?: "unknown"),
                "Getter" to if (node.getterBlock != null) "available" else "none",
                "Setter" to if (node.setterBlock != null) "available" else "none",
            )
        }
    }

    fun MarkdownBuilder.renderParameter(node: Parameter) {
        section("Parameter") {
            code("groovy") { SignatureFormatter.formatParameter(node) }
            node.initialExpression?.let {
                keyValue("Default Value" to it.text)
            }
        }
    }

    private fun modifiersString(node: ASTNode): String = buildString {
        val modifiers = when (node) {
            is MethodNode -> node.modifiers
            is FieldNode -> node.modifiers
            is ClassNode -> node.modifiers
            is PropertyNode -> node.modifiers
            else -> 0
        }
        val parts = mutableListOf<String>()
        if (Modifier.isPublic(modifiers)) parts += "public"
        if (Modifier.isPrivate(modifiers)) parts += "private"
        if (Modifier.isProtected(modifiers)) parts += "protected"
        if (Modifier.isStatic(modifiers)) parts += "static"
        if (Modifier.isFinal(modifiers)) parts += "final"
        if (Modifier.isAbstract(modifiers)) parts += "abstract"
        append(parts.joinToString(" "))
    }

    private fun parametersString(node: MethodNode): String =
        node.parameters.joinToString(", ") { "${it.displayType()} ${it.name}" }
}
