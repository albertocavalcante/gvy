// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.spi

import com.github.albertocavalcante.groovyparser.ast.CompilationUnit
import com.github.albertocavalcante.groovyparser.ast.Node
import com.github.albertocavalcante.groovyparser.ast.body.ClassDeclaration
import com.github.albertocavalcante.groovyparser.ast.body.MethodDeclaration
import com.github.albertocavalcante.groovyparser.ast.expr.BinaryExpr
import com.github.albertocavalcante.groovyparser.ast.expr.ClosureExpr
import com.github.albertocavalcante.groovyparser.ast.expr.Expression
import com.github.albertocavalcante.groovyparser.ast.expr.MethodCallExpr
import com.github.albertocavalcante.groovyparser.ast.expr.PropertyExpr
import com.github.albertocavalcante.groovyparser.ast.expr.VariableExpr
import com.github.albertocavalcante.groovyparser.ast.stmt.BlockStatement
import com.github.albertocavalcante.groovyparser.ast.stmt.ExpressionStatement
import com.github.albertocavalcante.groovyparser.ast.stmt.ForStatement
import com.github.albertocavalcante.groovyparser.ast.stmt.IfStatement
import com.github.albertocavalcante.groovyparser.ast.stmt.WhileStatement

/**
 * Default implementation of CpsAnalyzer that detects common CPS violations.
 *
 * This analyzer checks for patterns known to cause issues with Jenkins
 * workflow-cps plugin:
 *
 * - Closures passed to standard Groovy collection methods (each, collect, etc.)
 * - Thread operations (Thread.sleep, new Thread, etc.)
 * - Synchronized blocks
 * - Non-whitelisted method calls
 *
 * Note: This is a static analysis tool and may produce false positives.
 * Always test your pipelines in a real Jenkins environment.
 *
 * Deprecated: do not adopt this class. Its known defects are listed in the
 * deprecation message, and it is scheduled for removal in the next breaking
 * release (tracked under #2397).
 */
@Deprecated(
    message = "Unreliable and slated for removal. Known defects: matching is case-insensitive substring " +
        "(notifyTeam counts as notify, waitUntil as wait); every nested closure is reported; @NonCPS " +
        "method bodies are never visited so CPS_CALL_FROM_NON_CPS cannot fire; synchronized is " +
        "advertised but not handled; Expression roots passed directly are ignored; Thread usages are " +
        "reported twice. Use the Jenkins CPS checks instead; see kb/JENKINS_CPS_SANDBOX_CHECKS.md.",
    level = DeprecationLevel.WARNING,
)
class DefaultCpsAnalyzer : CpsAnalyzer {

    /**
     * Methods that commonly cause CPS issues when used with closures.
     */
    private val problematicClosureMethods = setOf(
        "each",
        "eachWithIndex",
        "collect",
        "collectEntries",
        "findAll",
        "find",
        "any",
        "every",
        "grep",
        "groupBy",
        "sort",
        "toSorted",
        "unique",
        "inject",
        "sum",
        "max",
        "min",
        "count",
        "withIndex",
        "indexed",
        "takeWhile",
        "dropWhile",
    )

    /**
     * Methods/classes known to be non-CPS-safe.
     */
    private val nonWhitelistedPatterns = setOf(
        "Thread.sleep",
        "Thread.start",
        "new Thread",
        "synchronized",
        "wait",
        "notify",
        "notifyAll",
        "Runtime.exec",
        "ProcessBuilder",
    )

    override fun isCpsCompatible(node: Node): Boolean = getCpsViolations(node).isEmpty()

    override fun getCpsViolations(node: Node): List<CpsViolation> {
        val violations = mutableListOf<CpsViolation>()
        analyzeNode(node, violations, false)
        return violations
    }

    override fun isNonCps(node: Node): Boolean {
        // Check for @NonCPS annotation using the Node.isNonCps helper
        return node.isNonCps
    }

    private fun analyzeNode(node: Node, violations: MutableList<CpsViolation>, inClosure: Boolean) {
        when (node) {
            is CompilationUnit -> {
                node.types.forEach { analyzeNode(it, violations, inClosure) }
            }

            is ClassDeclaration -> {
                node.methods.forEach { analyzeNode(it, violations, inClosure) }
            }

            is MethodDeclaration -> {
                analyzeMethodDeclaration(node, violations, inClosure)
            }

            else -> analyzeStatement(node, violations, inClosure)
        }
    }

    private fun analyzeMethodDeclaration(
        node: MethodDeclaration,
        violations: MutableList<CpsViolation>,
        inClosure: Boolean,
    ) {
        // Skip @NonCPS annotated methods - they don't need CPS analysis
        if (!node.isNonCps) {
            node.body?.let { analyzeNode(it, violations, inClosure) }
        }
    }

    private fun analyzeStatement(node: Node, violations: MutableList<CpsViolation>, inClosure: Boolean) {
        when (node) {
            is BlockStatement -> {
                node.statements.forEach { analyzeNode(it, violations, inClosure) }
            }

            is ExpressionStatement -> {
                analyzeExpression(node.expression, violations, inClosure)
            }

            is IfStatement -> {
                analyzeExpression(node.condition, violations, inClosure)
                analyzeNode(node.thenStatement, violations, inClosure)
                node.elseStatement?.let { analyzeNode(it, violations, inClosure) }
            }

            is ForStatement -> {
                analyzeExpression(node.collectionExpression, violations, inClosure)
                analyzeNode(node.body, violations, inClosure)
            }

            is WhileStatement -> {
                analyzeExpression(node.condition, violations, inClosure)
                analyzeNode(node.body, violations, inClosure)
            }
        }
    }

    private fun analyzeExpression(expr: Expression, violations: MutableList<CpsViolation>, inClosure: Boolean) {
        when (expr) {
            is MethodCallExpr -> {
                analyzeMethodCall(expr, violations, inClosure)
            }

            is ClosureExpr -> {
                // Closures inside CPS context need special handling
                if (inClosure) {
                    violations.add(
                        CpsViolation(
                            message = "Nested closure detected - may cause CPS serialization issues",
                            position = expr.range?.begin,
                            type = CpsViolationType.NON_SERIALIZABLE_CLOSURE,
                            node = expr,
                        ),
                    )
                }
                // Analyze closure body
                expr.body?.let { analyzeNode(it, violations, true) }
            }

            is BinaryExpr -> {
                analyzeExpression(expr.left, violations, inClosure)
                analyzeExpression(expr.right, violations, inClosure)
            }

            is PropertyExpr -> {
                analyzeExpression(expr.objectExpression, violations, inClosure)
            }
        }
    }

    private fun analyzeMethodCall(call: MethodCallExpr, violations: MutableList<CpsViolation>, inClosure: Boolean) {
        val methodName = call.methodName

        // Check for problematic closure methods
        if (methodName in problematicClosureMethods) {
            // Check if any argument is a closure
            val hasClosureArg = call.arguments.any { it is ClosureExpr }
            if (hasClosureArg) {
                violations.add(
                    CpsViolation(
                        message = "Method '$methodName' with closure argument may not be CPS-safe. " +
                            "Consider using Jenkins pipeline steps or @NonCPS annotation.",
                        position = call.range?.begin,
                        type = CpsViolationType.NON_SERIALIZABLE_CLOSURE,
                        node = call,
                    ),
                )
            }
        }

        // Check for non-whitelisted patterns
        val fullMethodName = buildMethodSignature(call)
        for (pattern in nonWhitelistedPatterns) {
            if (fullMethodName.contains(pattern, ignoreCase = true) ||
                methodName.equals(pattern, ignoreCase = true)
            ) {
                violations.add(
                    CpsViolation(
                        message = "Method '$fullMethodName' is not CPS-safe. " +
                            "This may cause pipeline serialization failures.",
                        position = call.range?.begin,
                        type = CpsViolationType.NON_WHITELISTED_METHOD,
                        node = call,
                    ),
                )
                break
            }
        }

        // Check for Thread-related calls
        if (methodName == "sleep" || methodName == "start") {
            val objExpr = call.objectExpression
            if (objExpr is VariableExpr &&
                objExpr.name == "Thread"
            ) {
                violations.add(
                    CpsViolation(
                        message = "Thread.$methodName() is not CPS-safe. " +
                            "Use Jenkins 'sleep' step instead.",
                        position = call.range?.begin,
                        type = CpsViolationType.NON_WHITELISTED_METHOD,
                        node = call,
                    ),
                )
            }
        }

        // Recursively analyze object expression and arguments
        call.objectExpression?.let { analyzeExpression(it, violations, inClosure) }
        call.arguments.forEach { analyzeExpression(it, violations, inClosure) }
    }

    private fun buildMethodSignature(call: MethodCallExpr): String {
        val objExpr = call.objectExpression
        return if (objExpr != null) {
            when (objExpr) {
                is VariableExpr ->
                    "${objExpr.name}.${call.methodName}"

                is PropertyExpr ->
                    "${objExpr.propertyName}.${call.methodName}"

                else -> call.methodName
            }
        } else {
            call.methodName
        }
    }
}
