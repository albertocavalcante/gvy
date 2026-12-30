// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import com.github.albertocavalcante.groovyparser.ast.AstPositionQuery
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.NodeRelationshipTracker
import com.github.albertocavalcante.groovyparser.ast.types.Position
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.PackageNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.ArrayExpression
import org.codehaus.groovy.ast.expr.AttributeExpression
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.BitwiseNegationExpression
import org.codehaus.groovy.ast.expr.BooleanExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.LambdaExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.MethodReferenceExpression
import org.codehaus.groovy.ast.expr.NotExpression
import org.codehaus.groovy.ast.expr.PostfixExpression
import org.codehaus.groovy.ast.expr.PrefixExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.RangeExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.SpreadMapExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TernaryExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.UnaryMinusExpression
import org.codehaus.groovy.ast.expr.UnaryPlusExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.AssertStatement
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.BreakStatement
import org.codehaus.groovy.ast.stmt.CaseStatement
import org.codehaus.groovy.ast.stmt.CatchStatement
import org.codehaus.groovy.ast.stmt.ContinueStatement
import org.codehaus.groovy.ast.stmt.DoWhileStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.ast.stmt.ForStatement
import org.codehaus.groovy.ast.stmt.IfStatement
import org.codehaus.groovy.ast.stmt.ReturnStatement
import org.codehaus.groovy.ast.stmt.Statement
import org.codehaus.groovy.ast.stmt.SwitchStatement
import org.codehaus.groovy.ast.stmt.ThrowStatement
import org.codehaus.groovy.ast.stmt.TryCatchStatement
import org.codehaus.groovy.ast.stmt.WhileStatement
import org.codehaus.groovy.control.Janitor
import java.net.URI

// ...
class RecursiveAstVisitor(private val tracker: NodeRelationshipTracker) : GroovyAstModel {
    // NOTE: Never write to stdout from LSP code paths (stdio mode): it corrupts the JSON-RPC stream.
    // Keep any temporary instrumentation behind logger debug/trace instead.
    private val logger = KotlinLogging.logger {}

    private lateinit var currentUri: URI
    private var currentModule: ModuleNode? = null
    private val positionQuery = AstPositionQuery(tracker)

    override fun getParent(node: ASTNode): ASTNode? = tracker.getParent(node)
    override fun getChildren(node: ASTNode): List<ASTNode> = tracker.getChildren(node)
    override fun getUri(node: ASTNode): URI? = tracker.getUri(node)
    override fun getNodes(uri: URI): List<ASTNode> = tracker.getNodes(uri)
    override fun getNodesInLineRange(uri: URI, startLine: Int, endLine: Int): List<ASTNode> =
        tracker.getNodesInLineRange(uri, startLine, endLine)
    override fun getAllNodes(): List<ASTNode> = tracker.getAllNodes()
    override fun getAllClassNodes(): List<ClassNode> = tracker.getAllClassNodes()
    override fun contains(ancestor: ASTNode, descendant: ASTNode): Boolean = tracker.contains(ancestor, descendant)
    override fun getNodeAt(uri: URI, position: Position): ASTNode? = positionQuery.getNodeAt(uri, position)
    override fun getNodeAt(uri: URI, line: Int, character: Int): ASTNode? =
        positionQuery.getNodeAt(uri, line, character)

    fun visitModule(module: ModuleNode, uri: URI) {
        currentUri = uri
        currentModule = module
        tracker.clear()
        if (logger.isDebugEnabled()) {
            logger.debug { "[DEBUG visitModule] module.classes size: ${module.classes.size}" }
            module.classes.forEach { cls ->
                logger.debug {
                    "  - ${cls.name} @ Line ${cls.lineNumber}:${cls.columnNumber}"
                }
            }
        }
        tracker.setModuleNode(uri, module)
        visitModuleNode(module)
    }

    private fun visitModuleNode(module: ModuleNode) {
        track(module) {
            module.`package`?.let { visitPackage(it) }
            module.imports?.forEach { visitImport(it) }
            module.starImports?.forEach { visitImport(it) }
            module.staticImports?.values?.forEach { visitImport(it) }
            module.staticStarImports?.values?.forEach { visitImport(it) }

            module.classes.forEach { visitClass(it) }
            module.statementBlock?.let { visitStatement(it) }
        }
    }

    private fun visitImport(importNode: ImportNode) {
        track(importNode) {
            visitAnnotations(importNode)
            // Track the imported type so position queries on the imported class name work.
            // This enables go-to-definition on import statements (e.g., `import org.junit.Test`).
            val type = importNode.type
            val reference = if (type != null && isSharedDefaultType(type)) importedReference(importNode, type) else type
            if (reference != null) {
                track(reference) { /* no-op */ }
            }
        }
    }

    /**
     * `import java.util.List` resolves to the JVM-wide shared node, which never belongs to this document. Track a
     * reference of this document's own instead, positioned where this import's source text names the class. The
     * shared node's fields are never read: another compile may restamp them at any moment (#1354).
     */
    private fun importedReference(importNode: ImportNode, shared: ClassNode): ClassNode? {
        val line = importNode.lineNumber
        val text = currentModule?.let { sourceLine(it, line) } ?: return null
        // Parser columns count code points; String indices count UTF-16 units
        val codePoints = text.codePointCount(0, text.length)
        val from = text.offsetByCodePoints(0, (importNode.columnNumber - 1).coerceIn(0, codePoints))
        val start = text.indexOf(importNode.className, startIndex = from)
        if (start < 0) return null
        val end = start + importNode.className.length
        return ClassHelper.makeWithoutCaching(shared.name).also { reference ->
            reference.setRedirect(shared)
            reference.lineNumber = line
            reference.columnNumber = text.codePointCount(0, start) + 1
            reference.lastLineNumber = line
            reference.lastColumnNumber = text.codePointCount(0, end) + 1
        }
    }

    private fun sourceLine(module: ModuleNode, line: Int): String? {
        if (line <= 0) return null
        val source = module.context?.source ?: return null
        val janitor = Janitor()
        return try {
            source.getLine(line, janitor)
        } finally {
            janitor.cleanup()
        }
    }

    private fun visitPackage(packageNode: PackageNode) {
        track(packageNode) {
            visitAnnotations(packageNode)
        }
    }

    private fun visitClass(classNode: ClassNode) {
        if (logger.isDebugEnabled()) {
            logger.debug {
                "[DEBUG visitClass] Visiting ${classNode.name} @ ${classNode.lineNumber}:${classNode.columnNumber}, " +
                    "shouldTrack=${shouldTrack(classNode)}, id=${System.identityHashCode(classNode)}"
            }
        }
        track(classNode) {
            visitAnnotations(classNode)
            // Track type references in the class header so navigation works for `extends` and `implements`.
            // The unresolved superclass is the use in this header (resolved, it redirects to the class); the resolved
            // one is the superclass's declaration, positioned in whichever file declares it, never this header.
            classNode.unresolvedSuperClass?.let {
                track(it) { /* no-op */ }
            }
            classNode.interfaces?.forEach { iface ->
                track(iface) { /* no-op */ }
            }
            classNode.properties?.forEach { visitProperty(it) }
            classNode.fields.forEach { visitField(it) }
            classNode.declaredConstructors.forEach { visitMethod(it) }
            classNode.methods.forEach { visitMethod(it) }
            classNode.objectInitializerStatements?.forEach { visitStatement(it) }
            classNode.innerClasses.forEach { visitClass(it) }
        }
    }

    private fun visitMethod(methodNode: MethodNode) {
        track(methodNode) {
            visitAnnotations(methodNode)
            // Track return type ClassNode so hover/definition works on return type references
            // e.g., "String getName()" - hovering on "String" should show String class info
            methodNode.returnType?.let { returnType ->
                track(returnType) { /* no-op */ }
            }
            // Track throws clause type ClassNodes so hover/definition works on exception types
            // e.g., "void foo() throws Exception" - hovering on "Exception" should show Exception class info
            methodNode.exceptions?.forEach { exceptionType ->
                track(exceptionType) { /* no-op */ }
            }
            methodNode.parameters?.forEach { visitParameter(it) }
            methodNode.code?.visit(codeVisitor)
        }
    }

    private fun visitField(fieldNode: FieldNode) {
        track(fieldNode) {
            visitAnnotations(fieldNode)
            // Track field type ClassNode so hover/definition works on field type references
            // e.g., "String name" - hovering on "String" should show String class info
            fieldNode.type?.let { fieldType ->
                track(fieldType) { /* no-op */ }
            }
            fieldNode.initialExpression?.visit(codeVisitor)
        }
    }

    private fun visitProperty(propertyNode: PropertyNode) {
        track(propertyNode) {
            visitAnnotations(propertyNode)
            propertyNode.getterBlock?.visit(codeVisitor)
            propertyNode.setterBlock?.visit(codeVisitor)
        }
    }

    private fun visitParameter(parameter: Parameter) {
        visitAnnotations(parameter)
        // FIXME: Parameter type hover doesn't work - see https://github.com/albertocavalcante/gvy/issues/865
        // We intentionally do NOT track parameter.type here because Groovy AST gives parameter types
        // position info that overlaps with the parameter name (lastColumnNumber includes trailing whitespace).
        // This causes position-based queries to return the type ClassNode instead of the Parameter when
        // hovering on the parameter NAME. The Parameter node itself provides sufficient info for hover/definition.
        track(parameter) {
            parameter.initialExpression?.visit(codeVisitor)
        }
    }

    private fun visitAnnotation(annotation: AnnotationNode) {
        track(annotation) {
            annotation.members?.values?.forEach { value ->
                if (value is Expression) {
                    value.visit(codeVisitor)
                }
            }
        }
    }

    private fun visitAnnotations(node: AnnotatedNode) {
        node.annotations?.forEach { visitAnnotation(it) }
    }

    private fun visitStatement(statement: Statement) {
        statement.visit(codeVisitor)
    }

    private fun shouldTrack(node: ASTNode): Boolean =
        node.lineNumber > 0 && node.columnNumber > 0 && !isSharedDefaultType(node)

    private inline fun track(node: ASTNode, block: () -> Unit) {
        if (shouldTrack(node)) {
            tracker.pushNode(node, currentUri)
            try {
                block()
            } finally {
                tracker.popNode()
            }
        } else {
            block()
        }
    }

    /**
     * Visitor that walks statements/expressions recursively while tracking parents.
     */
    private val codeVisitor = object : CodeVisitorSupport() {
        private inline fun <T : ASTNode> visitWithTracking(node: T, visitSuper: (T) -> Unit) {
            track(node) { visitSuper(node) }
        }

        override fun visitBlockStatement(block: BlockStatement) {
            visitWithTracking(block) { super.visitBlockStatement(it) }
        }

        override fun visitExpressionStatement(statement: ExpressionStatement) {
            visitWithTracking(statement) { super.visitExpressionStatement(it) }
        }

        override fun visitReturnStatement(statement: ReturnStatement) {
            visitWithTracking(statement) { super.visitReturnStatement(it) }
        }

        override fun visitThrowStatement(statement: ThrowStatement) {
            visitWithTracking(statement) { super.visitThrowStatement(it) }
        }

        override fun visitIfElse(ifElse: IfStatement) {
            visitWithTracking(ifElse) { super.visitIfElse(it) }
        }

        // TODO(#3029): Verify indexed-loop bindings for supported Groovy versions.
        override fun visitForLoop(forLoop: ForStatement) {
            visitWithTracking(forLoop) { loop ->
                loop.variable?.takeIf { it !== ForStatement.FOR_LOOP_DUMMY }?.let(::visitParameter)
                super.visitForLoop(loop)
            }
        }

        override fun visitWhileLoop(loop: WhileStatement) {
            visitWithTracking(loop) { super.visitWhileLoop(it) }
        }

        override fun visitDoWhileLoop(loop: DoWhileStatement) {
            visitWithTracking(loop) { super.visitDoWhileLoop(it) }
        }

        override fun visitTryCatchFinally(statement: TryCatchStatement) {
            // Record the try/catch node with the current parent (outer block/method)
            track(statement) {
                // no-op; just track the node itself
            }

            // Visit try block without try/catch on the stack so its parent stays the outer block
            statement.tryStatement?.visit(this)

            // Visit catches/finally with the try/catch on the stack to mirror delegate behavior
            track(statement) {
                statement.catchStatements?.forEach { visitCatchStatement(it) }
                statement.finallyStatement?.visit(this)
            }
        }

        override fun visitCatchStatement(statement: CatchStatement) {
            // Track catch node itself for parity, but visit its contents without catch on the stack
            // so that contained blocks keep TryCatchStatement as their parent.
            track(statement) {
                // no-op body; tracking only
            }
            statement.variable?.let { visitParameter(it) }
            statement.code?.visit(this)
        }

        override fun visitSwitch(statement: SwitchStatement) {
            visitWithTracking(statement) { super.visitSwitch(it) }
        }

        override fun visitCaseStatement(statement: CaseStatement) {
            visitWithTracking(statement) { super.visitCaseStatement(it) }
        }

        override fun visitBreakStatement(statement: BreakStatement) {
            visitWithTracking(statement) { super.visitBreakStatement(it) }
        }

        override fun visitContinueStatement(statement: ContinueStatement) {
            visitWithTracking(statement) { super.visitContinueStatement(it) }
        }

        override fun visitDeclarationExpression(expression: DeclarationExpression) {
            track(expression) {
                expression.leftExpression.visit(this)
                expression.rightExpression.visit(this)
            }
        }

        override fun visitBinaryExpression(expression: BinaryExpression) {
            visitWithTracking(expression) { super.visitBinaryExpression(it) }
        }

        override fun visitMethodCallExpression(call: MethodCallExpression) {
            // Match legacy delegate: track the call, but only visit argument elements (not the tuple itself).
            if (logger.isDebugEnabled()) {
                if (shouldTrack(call)) {
                    logger.debug {
                        "[visitMethodCallExpression] Tracking: ${call.methodAsString} " +
                            "@ ${call.lineNumber}:${call.columnNumber}-${call.lastLineNumber}:${call.lastColumnNumber}"
                    }
                } else {
                    logger.debug {
                        "[visitMethodCallExpression] SKIPPED (invalid position): ${call.methodAsString} " +
                            "@ ${call.lineNumber}:${call.columnNumber}"
                    }
                }
            }
            track(call) {
                val args = call.arguments
                if (args is TupleExpression) {
                    args.expressions?.forEach { it.visit(this) }
                } else {
                    args?.visit(this)
                }
                call.objectExpression?.visit(this)
                call.method?.visit(this)
            }
        }

        override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
            track(call) {
                // Track the referenced type so position queries inside `new TypeName(...)` can resolve to the type.
                if (logger.isDebugEnabled()) {
                    // NOTE: Stdout is reserved for JSON-RPC in stdio mode; debug output must go through the logger.
                    logger.debug {
                        "[visitConstructorCallExpression] Constructor type: ${call.type.name} " +
                            "@ ${call.type.lineNumber}:${call.type.columnNumber}, " +
                            "id=${System.identityHashCode(call.type)}"
                    }
                }
                track(call.type) { /* no-op */ }
                super.visitConstructorCallExpression(call)
            }
        }

        override fun visitPropertyExpression(expression: PropertyExpression) {
            if (logger.isDebugEnabled() && !shouldTrack(expression)) {
                logger.debug {
                    "[visitPropertyExpression] SKIPPED (invalid position): ${expression.propertyAsString} " +
                        "@ ${expression.lineNumber}:${expression.columnNumber}"
                }
            }
            visitWithTracking(expression) { super.visitPropertyExpression(it) }
        }

        override fun visitAttributeExpression(expression: AttributeExpression) {
            visitWithTracking(expression) { super.visitAttributeExpression(it) }
        }

        override fun visitPostfixExpression(expression: PostfixExpression) {
            visitWithTracking(expression) { super.visitPostfixExpression(it) }
        }

        override fun visitPrefixExpression(expression: PrefixExpression) {
            visitWithTracking(expression) { super.visitPrefixExpression(it) }
        }

        override fun visitVariableExpression(expression: VariableExpression) {
            visitWithTracking(expression) { super.visitVariableExpression(it) }
        }

        override fun visitConstantExpression(expression: ConstantExpression) {
            visitWithTracking(expression) { super.visitConstantExpression(it) }
        }

        override fun visitClosureExpression(expression: ClosureExpression) {
            visitWithTracking(expression) { expr ->
                expr.parameters?.forEach { param -> visitParameter(param) }
                super.visitClosureExpression(expr)
            }
        }

        override fun visitGStringExpression(expression: GStringExpression) {
            visitWithTracking(expression) { super.visitGStringExpression(it) }
        }

        override fun visitClassExpression(expression: ClassExpression) {
            visitWithTracking(expression) { super.visitClassExpression(it) }
        }

        override fun visitTupleExpression(expression: TupleExpression) {
            visitWithTracking(expression) { super.visitTupleExpression(it) }
        }

        override fun visitListExpression(expression: ListExpression) {
            visitWithTracking(expression) { super.visitListExpression(it) }
        }

        override fun visitMapExpression(expression: MapExpression) {
            visitWithTracking(expression) { super.visitMapExpression(it) }
        }

        override fun visitRangeExpression(expression: RangeExpression) {
            visitWithTracking(expression) { super.visitRangeExpression(it) }
        }

        override fun visitTernaryExpression(expression: TernaryExpression) {
            visitWithTracking(expression) { super.visitTernaryExpression(it) }
        }

        override fun visitSpreadExpression(expression: SpreadExpression) {
            visitWithTracking(expression) { super.visitSpreadExpression(it) }
        }

        override fun visitSpreadMapExpression(expression: SpreadMapExpression) {
            visitWithTracking(expression) { super.visitSpreadMapExpression(it) }
        }

        // === Issue #983: Missing visitor coverage for expression/statement types ===

        override fun visitArrayExpression(expression: ArrayExpression) {
            visitWithTracking(expression) { super.visitArrayExpression(it) }
        }

        override fun visitCastExpression(expression: CastExpression) {
            visitWithTracking(expression) { super.visitCastExpression(it) }
        }

        override fun visitUnaryMinusExpression(expression: UnaryMinusExpression) {
            visitWithTracking(expression) { super.visitUnaryMinusExpression(it) }
        }

        override fun visitUnaryPlusExpression(expression: UnaryPlusExpression) {
            visitWithTracking(expression) { super.visitUnaryPlusExpression(it) }
        }

        override fun visitNotExpression(expression: NotExpression) {
            visitWithTracking(expression) { super.visitNotExpression(it) }
        }

        override fun visitBooleanExpression(expression: BooleanExpression) {
            visitWithTracking(expression) { super.visitBooleanExpression(it) }
        }

        override fun visitStaticMethodCallExpression(call: StaticMethodCallExpression) {
            visitWithTracking(call) { super.visitStaticMethodCallExpression(it) }
        }

        override fun visitAssertStatement(statement: AssertStatement) {
            visitWithTracking(statement) { super.visitAssertStatement(it) }
        }

        override fun visitBitwiseNegationExpression(expression: BitwiseNegationExpression) {
            visitWithTracking(expression) { super.visitBitwiseNegationExpression(it) }
        }

        override fun visitMethodReferenceExpression(expression: MethodReferenceExpression) {
            visitWithTracking(expression) { super.visitMethodReferenceExpression(it) }
        }

        override fun visitLambdaExpression(expression: LambdaExpression) {
            visitWithTracking(expression) { super.visitLambdaExpression(it) }
        }
    }
}

/**
 * Whether [node] is one of Groovy's JVM-wide cached `ClassHelper` nodes (`groovy.lang.Script`, `Closure`,
 * `String`, ...). The parser stamps the position of a fully qualified reference to such a class (for example
 * `import groovy.lang.Script` in any file) onto the shared node, and every script class extends `Script`. Its
 * position therefore belongs to whichever file was compiled last, never to the document being indexed (#1354).
 */
fun isSharedDefaultType(node: ASTNode): Boolean = node is ClassNode && ClassHelper.isCachedType(node)
