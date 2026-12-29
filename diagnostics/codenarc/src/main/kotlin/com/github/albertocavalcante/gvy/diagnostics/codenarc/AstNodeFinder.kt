// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/**
 * Finds AST nodes by line number for precise diagnostic positioning.
 *
 * This class enables AST-aware diagnostic positioning by locating specific
 * AST nodes based on CodeNarc violation line numbers. Instead of using
 * heuristic string matching, we can extract exact positions from the AST.
 *
 * Uses the native Groovy AST (ModuleNode) which is already parsed and
 * cached by the LSP compilation service.
 *
 * @param moduleNode The native Groovy AST from compilation
 * @see AstAwareRangeCalculator for extracting ranges from found nodes
 */
class AstNodeFinder(private val moduleNode: ModuleNode) {

    private class DeclarationIndex(
        val classesByLine: Map<Int, ClassNode>,
        val methodsByLine: Map<Int, MethodNode>,
        val fieldsByLine: Map<Int, FieldNode>,
    )

    private val declarations: DeclarationIndex by lazy { buildDeclarationIndex() }

    private val importsByLine: Map<Int, ImportNode> by lazy { buildImportIndex() }

    private val variablesByLineAndName: Map<Pair<Int, String>, Variable> by lazy { buildVariableIndex() }

    /**
     * Find a ClassNode at the given line (for ClassName rule).
     *
     * Searches all classes in the module, including nested/inner classes.
     *
     * @param groovyLine 1-based line number from CodeNarc violation
     * @return The ClassNode declared at that line, or null if not found
     */
    fun findClassAtLine(groovyLine: Int): ClassNode? = declarations.classesByLine[groovyLine]

    /**
     * Find a MethodNode at the given line (for MethodName rule).
     *
     * Searches all classes in the module, including nested/inner classes.
     *
     * @param groovyLine 1-based line number from CodeNarc violation
     * @return The MethodNode declared at that line, or null if not found
     */
    fun findMethodAtLine(groovyLine: Int): MethodNode? = declarations.methodsByLine[groovyLine]

    /**
     * Find a FieldNode at the given line (for FieldName rule).
     *
     * Searches all classes in the module, including nested/inner classes.
     *
     * @param groovyLine 1-based line number from CodeNarc violation
     * @return The FieldNode declared at that line, or null if not found
     */
    fun findFieldAtLine(groovyLine: Int): FieldNode? = declarations.fieldsByLine[groovyLine]

    /**
     * Find a variable declaration at the given line (for UnusedVariable rule).
     *
     * Uses a visitor to traverse method bodies and find DeclarationExpressions.
     * Searches all classes in the module, including nested/inner classes.
     *
     * @param groovyLine 1-based line number from CodeNarc violation
     * @param variableName The variable name from the violation message
     * @return The Variable node, or null if not found
     */
    fun findVariableAtLine(groovyLine: Int, variableName: String): Variable? =
        variablesByLineAndName[groovyLine to variableName]

    /**
     * Find an ImportNode at the given line (for UnusedImport rule).
     *
     * Checks all import types: regular, star, static, and static star imports.
     *
     * @param groovyLine 1-based line number from CodeNarc violation
     * @return The ImportNode at that line, or null if not found
     */
    fun findImportAtLine(groovyLine: Int): ImportNode? = importsByLine[groovyLine]

    private fun buildDeclarationIndex(): DeclarationIndex {
        val classesByLine = HashMap<Int, ClassNode>()
        val methodsByLine = HashMap<Int, MethodNode>()
        val fieldsByLine = HashMap<Int, FieldNode>()
        visitAllClasses(moduleNode.classes) { classNode ->
            classesByLine.putIfAbsent(classNode.lineNumber, classNode)
            classNode.methods.forEach { method -> methodsByLine.putIfAbsent(method.lineNumber, method) }
            classNode.fields.forEach { field -> fieldsByLine.putIfAbsent(field.lineNumber, field) }
        }
        return DeclarationIndex(classesByLine, methodsByLine, fieldsByLine)
    }

    private fun buildImportIndex(): Map<Int, ImportNode> {
        val byLine = HashMap<Int, ImportNode>()
        moduleNode.imports.forEach { byLine.putIfAbsent(it.lineNumber, it) }
        moduleNode.starImports.forEach { byLine.putIfAbsent(it.lineNumber, it) }
        moduleNode.staticImports.values.forEach { byLine.putIfAbsent(it.lineNumber, it) }
        moduleNode.staticStarImports.values.forEach { byLine.putIfAbsent(it.lineNumber, it) }
        return byLine
    }

    private fun buildVariableIndex(): Map<Pair<Int, String>, Variable> {
        val byLineAndName = HashMap<Pair<Int, String>, Variable>()
        val visitor = VariableDeclarationIndexer(byLineAndName)
        visitAllClasses(moduleNode.classes) { classNode ->
            classNode.methods.forEach { method -> method.code?.visit(visitor) }
        }
        return byLineAndName
    }

    private fun visitAllClasses(classes: Iterable<ClassNode>, visit: (ClassNode) -> Unit) {
        for (classNode in classes) {
            visit(classNode)
            val innerClasses = classNode.innerClasses ?: continue
            while (innerClasses.hasNext()) {
                visitClassSubtree(innerClasses.next(), visit)
            }
        }
    }

    private fun visitClassSubtree(classNode: ClassNode, visit: (ClassNode) -> Unit) {
        visit(classNode)
        val innerClasses = classNode.innerClasses ?: return
        while (innerClasses.hasNext()) {
            visitClassSubtree(innerClasses.next(), visit)
        }
    }
}

/**
 * AST visitor that indexes every variable declaration in a module by (line, name) in a single pass.
 * Supports both simple declarations (def x = 1) and tuple declarations (def (x, y) = [1, 2]).
 */
private class VariableDeclarationIndexer(private val index: MutableMap<Pair<Int, String>, Variable>) :
    CodeVisitorSupport() {

    override fun visitDeclarationExpression(expression: DeclarationExpression) {
        val line = expression.lineNumber
        when (val left = expression.leftExpression) {
            is VariableExpression -> index.putIfAbsent(line to left.name, left)
            is TupleExpression -> left.expressions.forEach { expr ->
                if (expr is VariableExpression) {
                    index.putIfAbsent(line to expr.name, expr)
                }
            }
        }
        super.visitDeclarationExpression(expression)
    }
}
