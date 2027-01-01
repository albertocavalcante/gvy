// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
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
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderPropertyExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.ExpressionNodeRenderer.renderVariableExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderAnnotationNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderImportNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MetadataNodeRenderer.renderPackageNode
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.renderConstructorCallExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallDisplayFormatter.renderMethodCallExpression
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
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

/**
 * Service to generate compiler-free [HoverModel] cards for AST nodes using [GroovySemantics].
 * Delegates rendering to specialized renderer objects for different node types.
 */
class HoverContentGenerator(
    private val semantics: GroovySemantics,
    private val methodCallMetadataResolver: MethodCallMetadataResolver? = null,
) {

    /**
     * Generates a structured [HoverModel] for an AST node, or null when no hover card should be shown.
     */
    fun generateHoverModel(
        node: ASTNode,
        moduleNode: ModuleNode? = null,
        model: GroovyAstModel? = null,
        sourceText: String? = null,
    ): HoverModel? {
        val displayNode = if (node is StaticMethodCallExpression) node.asClassCall() else node
        return when {
            displayNode.isDeclarationNode() -> renderDeclarationNode(displayNode)
            displayNode.isExpressionNode() -> renderExpressionNode(displayNode, moduleNode, model, sourceText)
            displayNode.isMetadataNode() -> renderMetadataNode(displayNode)
            else -> defaultRender(displayNode)
        }
    }

    // Groovy rewrites some unqualified calls into static calls. Use the proven owner and existing
    // arguments for the same overload selection as Owner.method(), leaving the document AST intact.
    private fun StaticMethodCallExpression.asClassCall(): MethodCallExpression =
        MethodCallExpression(ClassExpression(ownerType), method, arguments).also {
            it.isImplicitThis = false
            it.copyNodeMetaData(this)
        }

    private fun renderDeclarationNode(node: ASTNode): HoverModel? = when (node) {
        is MethodNode -> renderMethodNode(node)
        is ClassNode -> renderClassNode(node)
        is FieldNode -> renderFieldNode(node)
        is PropertyNode -> renderPropertyNode(node)
        is Parameter -> renderParameter(node)
        else -> defaultRender(node)
    }

    private fun renderExpressionNode(
        node: ASTNode,
        moduleNode: ModuleNode?,
        model: GroovyAstModel?,
        sourceText: String?,
    ): HoverModel? = when (node) {
        is ClassExpression -> renderClassExpression(node)
        is VariableExpression -> renderVariableExpression(node, moduleNode, semantics)
        is DeclarationExpression -> renderDeclarationExpression(node, moduleNode, semantics)
        is MethodCallExpression -> renderMethodCallExpression(node, moduleNode, methodCallMetadataResolver, model)
        is ConstructorCallExpression -> renderConstructorCallExpression(node, model)
        is PropertyExpression -> renderPropertyExpression(node, moduleNode, semantics, model)
        is BinaryExpression -> renderBinaryExpression(node)
        is ClosureExpression -> renderClosureExpression(node)
        is ListExpression, is MapExpression -> null
        is ConstantExpression -> renderConstantExpression(node, model, sourceText)
        is GStringExpression -> renderGStringExpression(node, model)
        else -> defaultRender(node)
    }

    private fun renderClassExpression(node: ClassExpression): HoverModel = if (ClassHelper.isPrimitiveType(node.type)) {
        HoverModel(
            kind = HoverSymbolKind.PRIMITIVE_TYPE,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("primitive", BadgeTone.TYPE_ACCENT))),
            signature = SignatureBlock(code = node.type.name),
        )
    } else {
        renderClassNode(node.type.redirect())
    }

    private fun renderMetadataNode(node: ASTNode): HoverModel? = when (node) {
        is ImportNode -> renderImportNode(node)
        is PackageNode -> renderPackageNode(node)
        is AnnotationNode -> renderAnnotationNode(node)
        else -> defaultRender(node)
    }

    private fun defaultRender(node: ASTNode): HoverModel? {
        val preview = node.text
        if (preview.isBlank() || preview.startsWith("<not implemented yet")) {
            return null
        }
        return HoverModel(
            kind = HoverSymbolKind.EXPRESSION_FALLBACK,
            signature = SignatureBlock(code = preview.take(MAX_EXPRESSION_PREVIEW_LENGTH)),
        )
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
