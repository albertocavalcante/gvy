// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.detekt

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtPsiUtil

/**
 * Reports tautological test assertions that always pass without checking behavior.
 *
 * The rule is purely syntactic (PSI only) because the pull-request `lint` gate runs detekt without
 * type resolution (#2409). It reports:
 *
 * - `assertTrue(true, ...)` and `assertFalse(false, ...)` (including qualified calls such as
 *   `Assertions.assertTrue(true)`),
 * - AssertJ `assertThat(true).isTrue()`, `assertThat(false).isFalse()`, and
 *   `assertThat(x.size).isGreaterThanOrEqualTo(0)` / `assertThat(x.size).isNotNegative()`,
 * - non-negative size/length/count checks such as `assertTrue(list.size >= 0)`,
 *   `assertTrue(0 <= text.length)`, `assertTrue(items.count() >= 0)`, and their `assertFalse(< 0)`
 *   equivalents,
 * - complementary boolean tautologies such as `assertTrue(a || !a)` and `assertFalse(a && !a)`.
 *
 * Known limits are documented in `tools/detekt-rules/README.md`.
 */
internal class TestTautology(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "TestTautology",
        severity = Severity.Defect,
        description = "Reports tautological test assertions such as `assertTrue(true)`, `assertFalse(false)`, " +
            "`size >= 0`, and `a || !a` that always pass without checking behavior (#2507).",
        debt = Debt.FIVE_MINS,
    )

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val callee = (expression.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return
        val condition = when (callee) {
            "assertTrue" -> conditionArgument(expression)?.takeIf(::isAlwaysTrue)
            "assertFalse" -> conditionArgument(expression)?.takeIf(::isAlwaysFalse)
            else -> null
        } ?: return
        reportTautology(expression, condition)
    }

    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        val selector = expression.selectorExpression as? KtCallExpression ?: return
        val method = (selector.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return
        val assertThatArg = assertThatArgument(expression.receiverExpression) ?: return
        val isTautology = when (method) {
            "isTrue" -> selector.valueArguments.isEmpty() && assertThatArg.isBooleanConstant("true")
            "isFalse" -> selector.valueArguments.isEmpty() && assertThatArg.isBooleanConstant("false")
            "isNotNegative" -> selector.valueArguments.isEmpty() && assertThatArg.isNonNegativeSize()
            "isGreaterThanOrEqualTo" -> singleArg(selector)?.isZeroLiteral() == true &&
                assertThatArg.isNonNegativeSize()
            else -> false
        }
        if (isTautology) {
            reportTautology(expression, expression)
        }
    }

    private fun reportTautology(reported: KtExpression, anchor: KtExpression) {
        report(
            CodeSmell(
                issue,
                Entity.from(anchor),
                "`${reported.firstLine()}` is a tautological assertion that always passes without verifying " +
                    "behavior. Assert a concrete expected outcome or remove the vacuous check (#2507).",
            ),
        )
    }

    private fun conditionArgument(call: KtCallExpression): KtExpression? {
        val args = call.valueArguments
        if (args.isEmpty()) return null
        val named = args.firstOrNull { arg ->
            val name = arg.getArgumentName()?.asName?.asString()
            name == "actual" || name == "condition"
        }
        val selected = named ?: args.firstOrNull { !it.isNamed() } ?: return null
        return KtPsiUtil.deparenthesize(selected.getArgumentExpression())
    }

    private fun assertThatArgument(receiver: KtExpression): KtExpression? {
        val call = receiver.call() ?: return null
        if (call.calledName() != "assertThat") return null
        return singleArg(call)
    }

    private fun singleArg(call: KtCallExpression): KtExpression? =
        call.valueArguments.singleOrNull()?.getArgumentExpression()?.let(KtPsiUtil::deparenthesize)

    private fun isAlwaysTrue(expr: KtExpression): Boolean {
        if (expr.isBooleanConstant("true")) return true
        val binary = expr as? KtBinaryExpression ?: return false
        val left = binary.left?.let(KtPsiUtil::deparenthesize) ?: return false
        val right = binary.right?.let(KtPsiUtil::deparenthesize) ?: return false
        return when (binary.operationToken) {
            KtTokens.GTEQ -> left.isNonNegativeSize() && right.isZeroLiteral()
            KtTokens.LTEQ -> left.isZeroLiteral() && right.isNonNegativeSize()
            KtTokens.OROR -> isComplementary(left, right)
            else -> false
        }
    }

    private fun isAlwaysFalse(expr: KtExpression): Boolean {
        if (expr.isBooleanConstant("false")) return true
        val binary = expr as? KtBinaryExpression ?: return false
        val left = binary.left?.let(KtPsiUtil::deparenthesize) ?: return false
        val right = binary.right?.let(KtPsiUtil::deparenthesize) ?: return false
        return when (binary.operationToken) {
            KtTokens.LT -> left.isNonNegativeSize() && right.isZeroLiteral()
            KtTokens.GT -> left.isZeroLiteral() && right.isNonNegativeSize()
            KtTokens.ANDAND -> isComplementary(left, right)
            else -> false
        }
    }

    private fun isComplementary(left: KtExpression, right: KtExpression): Boolean =
        negatedTarget(left)?.let { normalized(it) == normalized(right) } == true ||
            negatedTarget(right)?.let { normalized(it) == normalized(left) } == true

    private fun negatedTarget(expr: KtExpression): KtExpression? {
        val prefix = expr as? KtPrefixExpression ?: return null
        if (prefix.operationToken != KtTokens.EXCL) return null
        return prefix.baseExpression?.let(KtPsiUtil::deparenthesize)
    }

    private fun normalized(expr: KtExpression): String = expr.text.replace(WHITESPACE, "")

    private fun KtExpression.isBooleanConstant(expected: String): Boolean =
        this is KtConstantExpression && text == expected

    private fun KtExpression.isZeroLiteral(): Boolean = this is KtConstantExpression && text in ZERO_LITERALS

    private fun KtExpression.isNonNegativeSize(): Boolean {
        val qualified = this as? KtDotQualifiedExpression ?: return false
        val selector = qualified.selectorExpression ?: return false
        return when (selector) {
            is KtNameReferenceExpression -> selector.getReferencedName() in NON_NEGATIVE_PROPERTIES
            is KtCallExpression -> selector.calledName() == "count" &&
                selector.valueArguments.all { it is KtLambdaArgument }
            else -> false
        }
    }

    private companion object {
        val NON_NEGATIVE_PROPERTIES = setOf("size", "length")
        val ZERO_LITERALS = setOf("0", "0L", "0l")
        val WHITESPACE = Regex("\\s+")
    }
}
