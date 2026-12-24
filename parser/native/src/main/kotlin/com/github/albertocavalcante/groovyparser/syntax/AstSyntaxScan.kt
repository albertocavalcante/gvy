// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeature
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassCodeVisitorSupport
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArrayExpression
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.LambdaExpression
import org.codehaus.groovy.ast.expr.MethodReferenceExpression
import org.codehaus.groovy.ast.stmt.DoWhileStatement
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.syntax.Types

/**
 * Finds the constructs that Groovy 4 keeps as distinct AST nodes: lambdas, method references, the 3.0 operators,
 * `do`/`while`, and array initializers.
 */
internal class AstSyntaxScan private constructor(
    private val lines: SourceLines,
    private val sink: (GroovySyntaxFeature, SourceRange) -> Unit,
) : ClassCodeVisitorSupport() {

    override fun getSourceUnit(): SourceUnit? = null

    override fun visitLambdaExpression(expression: LambdaExpression) {
        report(GroovySyntaxFeatures.LAMBDA, expression)
        super.visitLambdaExpression(expression)
    }

    override fun visitMethodReferenceExpression(expression: MethodReferenceExpression) {
        report(GroovySyntaxFeatures.METHOD_REFERENCE, expression)
        super.visitMethodReferenceExpression(expression)
    }

    override fun visitDoWhileLoop(loop: DoWhileStatement) {
        report(GroovySyntaxFeatures.DO_WHILE, loop)
        super.visitDoWhileLoop(loop)
    }

    override fun visitArrayExpression(expression: ArrayExpression) {
        // `new int[] { 1, 2 }` has no size expressions; `new int[3]` and `new int[2][3]` do.
        if (expression.sizeExpression == null) report(GroovySyntaxFeatures.ARRAY_INITIALIZER, expression)
        super.visitArrayExpression(expression)
    }

    override fun visitBinaryExpression(expression: BinaryExpression) {
        val operator = expression.operation
        val feature = when {
            operator.type == Types.COMPARE_NOT_IN -> GroovySyntaxFeatures.NOT_IN
            operator.type == Types.COMPARE_NOT_INSTANCEOF -> GroovySyntaxFeatures.NOT_INSTANCEOF
            operator.type == Types.COMPARE_IDENTICAL || operator.type == Types.COMPARE_NOT_IDENTICAL ->
                GroovySyntaxFeatures.IDENTITY_COMPARISON
            operator.type == Types.ELVIS_EQUAL -> GroovySyntaxFeatures.ELVIS_ASSIGNMENT
            operator.type == Types.LEFT_SQUARE_BRACKET && expression.isSafe -> GroovySyntaxFeatures.SAFE_INDEX
            else -> null
        }
        if (feature != null && operator.startLine > 0) {
            // Point at the operator itself; operators never span lines.
            val endColumn = operator.startColumn + operator.text.length
            sink(feature, lines.groovyRange(operator.startLine, operator.startColumn, operator.startLine, endColumn))
        }
        super.visitBinaryExpression(expression)
    }

    private fun report(feature: GroovySyntaxFeature, node: ASTNode) {
        // Nodes the compiler synthesises have no source position.
        if (node.lineNumber < 1 || node.lastLineNumber < 1) return
        sink(
            feature,
            lines.groovyRange(node.lineNumber, node.columnNumber, node.lastLineNumber, node.lastColumnNumber),
        )
    }

    companion object {
        fun scan(module: ModuleNode, lines: SourceLines, sink: (GroovySyntaxFeature, SourceRange) -> Unit) {
            val scan = AstSyntaxScan(lines, sink)
            module.classes.forEach { scan.visitClass(it) }
        }
    }
}
