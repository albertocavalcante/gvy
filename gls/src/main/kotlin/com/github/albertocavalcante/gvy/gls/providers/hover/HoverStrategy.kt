// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ModuleNode

/**
 * Strategy interface for generating hover information for specific AST node types.
 *
 * Each strategy is responsible for:
 * 1. Determining if it can handle a given node type
 * 2. Generating a compiler-free [HoverModel] for that node
 *
 * Strategies never emit LSP [org.eclipse.lsp4j.Hover] or raw Markdown strings directly;
 * [HoverProvider] renders the final enriched [HoverModel] once at the provider boundary.
 */
interface HoverStrategy {
    /**
     * Determines if this strategy can handle the given node.
     *
     * @param node The AST node to check
     * @return true if this strategy can generate hover content for this node
     */
    fun canHandle(node: ASTNode): Boolean

    /**
     * Generates a structured hover model for the given node.
     *
     * @param node The AST node to generate hover for
     * @param context Additional context needed for hover generation
     * @return Structured [HoverModel], or null if unable to generate
     */
    fun generateHover(node: ASTNode, context: HoverContext): HoverModel?
}

/**
 * Context information needed for hover generation.
 *
 * @property moduleNode The module containing the node (if available)
 * @property contentGenerator The service for generating hover models
 * @property documentUri The URI of the document containing the node
 * @property astModel Parent/child index of the document, when available (needed to see a node's context)
 * @property reliableSource Whether the parsed source was clean and non-degraded
 * @property sourceText Full source text of the document, when available (for contextual literal inspection)
 */
data class HoverContext(
    val moduleNode: ModuleNode?,
    val contentGenerator: HoverContentGenerator,
    val documentUri: java.net.URI,
    val astModel: GroovyAstModel? = null,
    val reliableSource: Boolean = false,
    val sourceText: String? = null,
) {
    internal fun render(node: ASTNode): HoverModel? =
        contentGenerator.generateHoverModel(node, moduleNode, astModel, sourceText)
}
