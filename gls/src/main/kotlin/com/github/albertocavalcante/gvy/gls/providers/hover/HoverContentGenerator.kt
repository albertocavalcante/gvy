// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovylsp.markdown.dsl.MarkdownBuilder
import com.github.albertocavalcante.groovylsp.markdown.dsl.markdown
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.errors.GroovyParserResult
import com.github.albertocavalcante.groovyparser.errors.toGroovyParserResult
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderClassNode
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderFieldNode
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderMethodNode
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderParameter
import com.github.albertocavalcante.gvy.gls.providers.hover.DeclarationNodeRenderer.renderPropertyNode
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderBinaryExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderClosureExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderConstantExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderDeclarationExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderGStringExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderListExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderMapExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderPropertyExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderVariableExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderAnnotationNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderImportNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderPackageNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.renderConstructorCallExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.renderMethodCallExpression
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.PackageNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.jsonrpc.messages.Either

/**
 * Service to generate hover content for AST nodes using SemanticTypeResolver.
 * Delegates rendering to specialized renderer objects for different node types.
 */
class HoverContentGenerator(
    private val semanticResolver: SemanticTypeResolver,
    private val methodCallMetadataResolver: MethodCallMetadataResolver? = null,
) {

    /**
     * Generate hover for an AST node.
     */
    fun generateHover(
        node: ASTNode,
        moduleNode: ModuleNode? = null,
        model: GroovyAstModel? = null,
    ): GroovyParserResult<Hover> {
        val content = markdown {
            val displayNode = if (node is StaticMethodCallExpression) node.asClassCall() else node
            renderNode(displayNode, moduleNode, model)
        }

        val markupContent = MarkupContent().apply {
            kind = MarkupKind.MARKDOWN
            value = content
        }

        return Hover().apply {
            contents = Either.forRight(markupContent)
        }.toGroovyParserResult()
    }

    // Groovy rewrites some unqualified calls into static calls. Use the proven owner and existing
    // arguments for the same overload selection as Owner.method(), leaving the document AST intact.
    private fun StaticMethodCallExpression.asClassCall(): MethodCallExpression =
        MethodCallExpression(ClassExpression(ownerType), method, arguments).also {
            it.isImplicitThis = false
            it.copyNodeMetaData(this)
        }

    private fun MarkdownBuilder.renderNode(node: ASTNode, moduleNode: ModuleNode?, model: GroovyAstModel?) {
        when {
            node.isDeclarationNode() -> renderDeclarationNode(node, moduleNode)
            node.isExpressionNode() -> renderExpressionNode(node, moduleNode, model)
            node.isMetadataNode() -> renderMetadataNode(node)
            else -> defaultRender(node)
        }
    }

    @Suppress("UNUSED_PARAMETER") // moduleNode reserved for future semantic resolution in properties/fields
    private fun MarkdownBuilder.renderDeclarationNode(node: ASTNode, moduleNode: ModuleNode?) = when (node) {
        is MethodNode -> renderMethodNode(node)
        is ClassNode -> renderClassNode(node)
        is FieldNode -> renderFieldNode(node)
        is PropertyNode -> renderPropertyNode(node)
        is Parameter -> renderParameter(node)
        else -> defaultRender(node)
    }

    private fun MarkdownBuilder.renderExpressionNode(node: ASTNode, moduleNode: ModuleNode?, model: GroovyAstModel?) =
        when (node) {
            is ClassExpression -> renderClassExpression(node)
            is VariableExpression -> renderVariableExpression(node, moduleNode, semanticResolver)
            is DeclarationExpression -> renderDeclarationExpression(node, moduleNode, semanticResolver)
            is MethodCallExpression -> renderMethodCallExpression(node, moduleNode, methodCallMetadataResolver, model)
            is ConstructorCallExpression -> renderConstructorCallExpression(node, model)
            is PropertyExpression -> renderPropertyExpression(node, moduleNode, semanticResolver, model)
            is BinaryExpression -> renderBinaryExpression(node)
            is ClosureExpression -> renderClosureExpression(node)
            is ListExpression -> renderListExpression(node)
            is MapExpression -> renderMapExpression(node)
            is ConstantExpression -> renderConstantExpression(node)
            is GStringExpression -> renderGStringExpression(node)
            else -> defaultRender(node)
        }

    private fun MarkdownBuilder.renderClassExpression(node: ClassExpression) {
        if (ClassHelper.isPrimitiveType(node.type)) {
            section("Primitive Type") {
                code("groovy") { node.type.name }
            }
        } else {
            renderClassNode(node.type.redirect())
            keyValue("Qualified Name" to node.type.name)
        }
    }

    private fun MarkdownBuilder.renderMetadataNode(node: ASTNode) = when (node) {
        is ImportNode -> renderImportNode(node)
        is PackageNode -> renderPackageNode(node)
        is AnnotationNode -> renderAnnotationNode(node)
        else -> defaultRender(node)
    }

    private fun MarkdownBuilder.defaultRender(node: ASTNode) {
        section("Expression") {
            val preview = node.text
            if (preview.isNotBlank() && !preview.startsWith("<not implemented yet")) {
                code { preview.take(MAX_EXPRESSION_PREVIEW_LENGTH) }
            } else {
                text("No additional symbol information is available.")
            }
        }
    }

    // Node Classification Helpers
    private fun ASTNode.isDeclarationNode(): Boolean = this is MethodNode || this is ClassNode ||
        this is FieldNode || this is PropertyNode || this is Parameter

    private fun ASTNode.isExpressionNode(): Boolean = when (this) {
        is VariableExpression,
        is MethodCallExpression,
        is ConstructorCallExpression,
        is PropertyExpression,
        is BinaryExpression,
        is DeclarationExpression,
        is ClosureExpression,
        is ListExpression,
        is MapExpression,
        is ConstantExpression,
        is GStringExpression,
        is ClassExpression,
        -> true
        else -> false
    }

    private fun ASTNode.isMetadataNode(): Boolean = this is ImportNode || this is PackageNode || this is AnnotationNode

    private companion object {
        const val MAX_EXPRESSION_PREVIEW_LENGTH = 240
    }
}
