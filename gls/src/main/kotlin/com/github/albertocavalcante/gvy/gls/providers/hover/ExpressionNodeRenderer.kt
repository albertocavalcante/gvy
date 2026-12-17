// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovylsp.markdown.dsl.MarkdownBuilder
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.isDynamic
import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayType
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/**
 * Renders expression nodes to markdown hover content.
 */
internal object ExpressionNodeRenderer {
    // Display limits for collection literals in hover content
    @Suppress("MagicNumber") // UI display constants
    private const val MAX_LIST_ELEMENTS_FULL_DISPLAY = 5
    private const val MAX_LIST_ELEMENTS_PREVIEW = 3
    private const val MAX_MAP_ENTRIES_FULL_DISPLAY = 3
    private const val MAX_MAP_ENTRIES_PREVIEW = 2

    fun MarkdownBuilder.renderVariableExpression(
        node: VariableExpression,
        moduleNode: ModuleNode?,
        semanticResolver: SemanticTypeResolver,
    ) {
        if (!node.type.isDynamic() || node.declaresObject()) {
            code("groovy") { "${SignatureFormatter.formatType(node.writtenType())} ${node.name}" }
            return
        }

        val type = if (moduleNode != null) {
            semanticResolver.resolveType(node, moduleNode)
        } else {
            semanticResolver.toSemanticType(node.type)
        }
        val displayType = SemanticTypeFormatter.formatForDeclaration(type)
        code("groovy") { "$displayType ${node.name}" }
        val description = SemanticTypeFormatter.formatForHover(type)
        if (type !is SemanticType.Dynamic && description != displayType) {
            keyValue("Inferred Type" to description)
        }
    }

    private fun VariableExpression.declaresObject(): Boolean {
        // An unbound Object-shaped expression alone is also how Groovy represents dynamic reads.
        val binding = accessedVariable ?: return false
        return !binding.isDynamicTyped && binding.originType.name == "java.lang.Object"
    }

    fun MarkdownBuilder.renderDeclarationExpression(
        node: DeclarationExpression,
        moduleNode: ModuleNode?,
        semanticResolver: SemanticTypeResolver,
    ) {
        val varExpr = node.leftExpression as? VariableExpression
        val name = varExpr?.name ?: "unknown"

        val inferred = if (moduleNode != null) {
            semanticResolver.resolveType(node.rightExpression, moduleNode)
        } else {
            semanticResolver.toSemanticType(node.leftExpression.type)
        }
        // A type written in the declaration is the variable's type; only `def` is inferred from the initialiser.
        val declared = varExpr?.takeUnless { it.isDynamicTyped }?.originType?.let(semanticResolver::toSemanticType)
        val type = declared ?: inferred
        // `Object` reads as dynamic to the resolver, but the user wrote it.
        val displayType = when {
            varExpr?.declaresObject() == true -> "Object"
            // What was written, with its type arguments; the semantic type of a declaration carries none.
            varExpr != null && declared != null -> SignatureFormatter.formatType(varExpr.originType)
            else -> SemanticTypeFormatter.formatForDeclaration(type)
        }
        // The initialiser can say more than the declaration (`Animal a = new Dog()`), unless its type says nothing.
        val inferredOrDeclared = inferred.takeIf { declared == null || it.isInformative() } ?: type

        section("Variable Declaration") {
            code("groovy") { "$displayType $name" }
            keyValue(
                "Inferred Type" to SemanticTypeFormatter.formatForHover(inferredOrDeclared),
                "Name" to name,
                "Initial Value" to node.rightExpression.text,
            )
        }
    }

    fun MarkdownBuilder.renderPropertyExpression(
        node: PropertyExpression,
        moduleNode: ModuleNode?,
        semanticResolver: SemanticTypeResolver,
        model: GroovyAstModel?,
    ) {
        val propertyName = node.propertyAsString ?: node.property.text
        val objectExpr = node.objectExpression
        val objectType = thisReceiverType(node, model)
            ?: propertyExpressionType(objectExpr, moduleNode, semanticResolver)
            ?: "def"

        // The parser also marks a spread (`*.`) as safe; only a written `?.` is a safe navigation.
        val safeNavigation = node.isSafe && !node.isSpreadSafe

        section("Property Access") {
            code("groovy") { node.displayArgument() }
            keyValue(
                listOfNotNull(
                    "Property" to propertyName,
                    "Object Type" to objectType,
                    // `?.` is unusual enough to call out; a plain `.` needs no row.
                    ("Safe Navigation" to "true").takeIf { safeNavigation },
                ),
            )

            val propertyType = propertyExpressionType(node, moduleNode, semanticResolver)
            if (propertyType != null) {
                keyValue("Property Type" to propertyType)
            }
        }
    }

    private fun propertyExpressionType(
        expression: Expression,
        moduleNode: ModuleNode?,
        semanticResolver: SemanticTypeResolver,
    ): String? {
        if (!ClassHelper.isDynamicTyped(expression.type)) {
            return expression.type.displayName()
        }
        if (moduleNode == null) {
            return null
        }

        return when (val type = semanticResolver.resolveType(expression, moduleNode)) {
            is SemanticType.Dynamic, is SemanticType.Unknown, is SemanticType.Null -> null
            else -> SemanticTypeFormatter.formatForHover(type)
        }
    }

    fun MarkdownBuilder.renderBinaryExpression(node: BinaryExpression) {
        section("Binary Expression") {
            code("groovy") { node.operation.text }
            keyValue(
                "Operator" to node.operation.text,
                "Left Type" to node.leftExpression.writtenType().displayName(),
                "Right Type" to node.rightExpression.writtenType().displayName(),
            )
        }
    }

    fun MarkdownBuilder.renderClosureExpression(node: ClosureExpression) {
        section("Closure") {
            code("groovy") { "{ ${node.parametersString()} -> ... }" }
            val variablesInScope = node.variableScope
                ?.declaredVariables
                ?.keys
                ?.joinToString(", ")
                ?: ""
            keyValue(
                "Parameters" to node.parametersString(),
                "Variables in Scope" to variablesInScope,
            )
        }
    }

    fun MarkdownBuilder.renderListExpression(node: ListExpression) {
        val elementCount = node.expressions.size
        val listType = node.type.displayName()

        section("List Literal") {
            code("groovy") {
                if (elementCount <= MAX_LIST_ELEMENTS_FULL_DISPLAY) {
                    "[${node.expressions.joinToString(", ") { it.text }}]"
                } else {
                    "[${node.expressions.take(MAX_LIST_ELEMENTS_PREVIEW).joinToString(", ") { it.text }}, ...]"
                }
            }
            keyValue(
                "Type" to listType,
                "Size" to elementCount.toString(),
            )

            if (elementCount > 0) {
                val elementTypes = node.expressions
                    .map { it.type.displayName() }
                    .distinct()
                    .joinToString(", ")
                keyValue("Element Types" to elementTypes)
            }
        }
    }

    fun MarkdownBuilder.renderMapExpression(node: MapExpression) {
        val entryCount = node.mapEntryExpressions.size
        val mapType = node.type.displayName()

        section("Map Literal") {
            code("groovy") {
                if (entryCount == 0) {
                    "[:]"
                } else if (entryCount <= MAX_MAP_ENTRIES_FULL_DISPLAY) {
                    "[${node.mapEntryExpressions.joinToString(", ") {
                        "${it.keyExpression.text}: ${it.valueExpression.text}"
                    }}]"
                } else {
                    "[${node.mapEntryExpressions.take(MAX_MAP_ENTRIES_PREVIEW).joinToString(", ") {
                        "${it.keyExpression.text}: ${it.valueExpression.text}"
                    }}, ...]"
                }
            }
            keyValue(
                "Type" to mapType,
                "Size" to entryCount.toString(),
            )

            if (entryCount > 0) {
                val keyTypes = node.mapEntryExpressions
                    .map { it.keyExpression.type.displayName() }
                    .distinct()
                    .joinToString(", ")
                val valueTypes = node.mapEntryExpressions
                    .map { it.valueExpression.type.displayName() }
                    .distinct()
                    .joinToString(", ")

                keyValue(
                    "Key Types" to keyTypes,
                    "Value Types" to valueTypes,
                )
            }
        }
    }

    fun MarkdownBuilder.renderConstantExpression(node: ConstantExpression) {
        val typeDescription = when (node.type.name) {
            "java.lang.String" -> "String literal"
            "java.lang.Integer", "int" -> "Integer literal"
            "java.lang.Double", "double" -> "Double literal"
            "java.lang.Boolean", "boolean" -> "Boolean literal"
            else -> "Constant"
        }

        section(typeDescription) {
            code("groovy") { node.displayArgument() }
            keyValue(
                "Value" to (node.value?.toString() ?: "null"),
                "Type" to node.type.displayName(),
            )
        }
    }

    fun MarkdownBuilder.renderGStringExpression(node: GStringExpression) {
        section("GString") {
            code("groovy") { node.displayArgument() }
            text("Interpolated string expression")
        }
    }

    private fun ClosureExpression.parametersString(): String =
        parameters?.joinToString(", ") { "${it.displayType()} ${it.name}" } ?: ""
}

/** Whether the type names something: not unknown, dynamic or `null`, in any of its parts. */
private fun SemanticType.isInformative(): Boolean = when (this) {
    is SemanticType.Unknown, is SemanticType.Dynamic, SemanticType.Null -> false
    is SemanticType.Primitive -> true
    is SemanticType.Known -> typeArgs.all { it.isInformative() }
    is SemanticType.Array -> componentType.isInformative()
    is SemanticType.Union -> types.all { it.isInformative() }
}

/**
 * The type as declared: Groovy boxes a primitive in [VariableExpression.getType] and keeps what was written. Any other
 * expression has only its type.
 */
private fun Expression.writtenType(): ClassNode =
    (this as? VariableExpression)?.originType?.takeIf { ClassHelper.isPrimitiveType(it) } ?: type
