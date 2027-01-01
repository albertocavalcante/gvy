// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.strategies

import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContext
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import org.codehaus.groovy.ast.ASTNode

/**
 * Fallback strategy for generating hover information for any AST node.
 * This should be the last strategy in the chain as it accepts all nodes.
 *
 * Note: This strategy cannot use TypedHoverStrategy since it needs to accept
 * all node types rather than a specific type.
 */
class GenericHoverStrategy : HoverStrategy {
    // Plain literals are owned by LiteralHoverStrategy; declining them avoids evaluating HoverContentGenerator twice.
    override fun canHandle(node: ASTNode): Boolean = !LiteralHoverStrategy.isLiteralNode(node)

    override fun generateHover(node: ASTNode, context: HoverContext): HoverModel? = context.render(node)
}
