// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.inlayhints

import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.messages.Either

/**
 * Strategy for generating type inlay hints for `def` variable declarations.
 *
 * This strategy shows the inferred type after variable names in declarations
 * where the type is dynamic/def. For example:
 * ```groovy
 * def name = "hello"  // Shows: def name: String = "hello"
 * ```
 *
 * Type hints are only shown when:
 * - The variable is declared with `def` (dynamic type)
 * - The type can be successfully inferred
 * - The inferred type is not Object/def/null/unresolved (provides no useful information)
 */
class TypeInlayHintStrategy : InlayHintStrategy {
    override fun canHandle(node: ASTNode, context: HintContext): Boolean =
        context.config.typeHints && node is DeclarationExpression

    @Suppress("ReturnCount") // Multiple validation checks require early returns
    override fun generateHints(node: ASTNode, context: HintContext): List<InlayHint> {
        val decl = node as DeclarationExpression
        val varExpr = decl.leftExpression as? VariableExpression ?: return emptyList()

        // Only show type hints for dynamic/def declarations with valid source positions
        if (!varExpr.isDynamicTyped || !hasValidPosition(varExpr)) {
            return emptyList()
        }

        val rightExpr = decl.rightExpression
        val semanticType = runCatching {
            context.moduleNode?.let { context.semantics.resolveType(rightExpr, it) }
                ?: SemanticType.Unknown("No module context available")
        }.getOrElse {
            context.logger.debug(it) { "Failed to resolve type for ${varExpr.name}" }
            return emptyList()
        }
        val inferredType = SemanticTypeFormatter.format(semanticType)

        if (InlayHintsTypes.isDynamicType(inferredType)) {
            // Don't show hints for Object/def (no useful information)
            return emptyList()
        }

        // The formatter already gives simple names (e.g., "ArrayList<Integer>", nested types as "Outer.Inner");
        // simplifying again would cut a nested type down to "Inner".
        val displayType = inferredType

        // Position the hint after the variable name, projected to UTF-16 columns
        val nameCodePoints = varExpr.name.codePointCount(0, varExpr.name.length)
        val position = context.toProtocolPosition(
            Position(
                varExpr.lineNumber - 1, // Convert to 0-indexed
                varExpr.columnNumber - 1 + nameCodePoints,
            ),
        )

        return listOf(
            InlayHint(position, Either.forLeft(": $displayType")).apply {
                kind = InlayHintKind.Type
                paddingLeft = true
            },
        )
    }

    private fun hasValidPosition(node: ASTNode): Boolean = node.lineNumber > 0 && node.columnNumber > 0
}
