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
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLabeledExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * Reports broad `catch (e: Exception)` and `catch (t: Throwable)` clauses inside suspending functions or
 * coroutine builder lambdas that can swallow `CancellationException`.
 *
 * Swallowing `CancellationException` breaks Kotlin structured concurrency: cancelled requests keep running,
 * leak resources, or return bogus fallback values instead of cancelling (#2474). Add a prior
 * `catch (e: CancellationException) { throw e }` clause or guard the catch body with
 * `rethrowIfCancellationOrError` or `ensureActive`.
 *
 * The rule is purely syntactic (PSI only) because the pull-request `lint` gate runs detekt without type
 * resolution (#2409). Test and benchmark source sets are excluded in `tools/lint/detekt.yml`. Known limits are
 * in `tools/detekt-rules/README.md`.
 */
internal class SwallowedCancellationInSuspend(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "SwallowedCancellationInSuspend",
        severity = Severity.Defect,
        description = "Reports broad `Exception` or `Throwable` catch clauses in suspending or coroutine " +
            "builder code that can swallow `CancellationException` (#2474).",
        debt = Debt.FIVE_MINS,
    )

    private var cancellationNames: Set<String> = setOf(CANCELLATION_EXCEPTION)

    override fun visitKtFile(file: KtFile) {
        cancellationNames = cancellationNamesIn(file)
        super.visitKtFile(file)
    }

    override fun visitTryExpression(expression: KtTryExpression) {
        super.visitTryExpression(expression)
        val clauses = expression.catchClauses
        if (clauses.isEmpty() || !isInSuspendingContext(expression)) return

        var sawCancellationCatch = false
        for (clause in clauses) {
            val caughtType = clause.caughtTypeName()
            if (caughtType != null && isCancellationType(caughtType)) {
                sawCancellationCatch = true
            } else if (caughtType != null && !sawCancellationCatch && isSwallowingClause(clause, caughtType)) {
                reportSwallowedCancellation(clause, caughtType)
            }
        }
    }

    private fun reportSwallowedCancellation(clause: KtCatchClause, caughtType: String) {
        report(
            CodeSmell(
                issue,
                Entity.from(clause),
                "`${clause.firstLine()}` catches `$caughtType` inside a suspending context without rethrowing " +
                    "`CancellationException`, which breaks structured concurrency. Add a prior " +
                    "`catch (e: CancellationException) { throw e }` clause or call " +
                    "`rethrowIfCancellationOrError` / `ensureActive` (#2474).",
            ),
        )
    }

    private fun isSwallowingClause(clause: KtCatchClause, caughtType: String): Boolean =
        caughtType in BROAD_EXCEPTION_TYPES &&
            !handlesCancellation(clause.catchBody) &&
            !unconditionallyRethrowsParameter(clause)

    private fun unconditionallyRethrowsParameter(clause: KtCatchClause): Boolean {
        val paramName = clause.catchParameter?.name ?: return false
        val body = clause.catchBody as? KtBlockExpression ?: return false
        val lastThrow = body.statements.lastOrNull() as? KtThrowExpression
        val thrownName = (lastThrow?.thrownExpression as? KtNameReferenceExpression)?.getReferencedName()
        return thrownName == paramName && !hasEarlyReturn(body)
    }

    private fun hasEarlyReturn(body: KtBlockExpression): Boolean =
        PsiTreeUtil.findChildrenOfType(body, KtReturnExpression::class.java).any { it.getLabelName() == null }

    private fun isCancellationType(qualifiedType: String): Boolean =
        qualifiedType in cancellationNames || qualifiedType.endsWith(".$CANCELLATION_EXCEPTION")

    private fun KtCatchClause.caughtTypeName(): String? {
        val userType = catchParameter?.typeReference?.typeElement as? KtUserType ?: return null
        return userType.qualifiedName()
    }

    private fun handlesCancellation(body: KtExpression?): Boolean {
        if (body == null) return false
        val references = PsiTreeUtil.findChildrenOfType(body, KtNameReferenceExpression::class.java)
        return references.any { ref ->
            val name = ref.getReferencedName()
            name in CANCELLATION_GUARD_CALLS || name in cancellationNames
        }
    }

    private fun isInSuspendingContext(expression: KtTryExpression): Boolean =
        expression.parents.firstNotNullOfOrNull(::suspendingContextDecision) == true

    private fun suspendingContextDecision(element: PsiElement): Boolean? = when (element) {
        is KtNamedFunction -> element.hasModifier(KtTokens.SUSPEND_KEYWORD)
        is KtLambdaExpression -> if (isCoroutineBuilderLambda(element)) true else null
        is KtClassOrObject,
        is KtPropertyAccessor,
        is KtSecondaryConstructor,
        is KtAnonymousInitializer,
        -> false
        else -> null
    }

    private fun isCoroutineBuilderLambda(lambda: KtLambdaExpression): Boolean {
        val unwrapped = (lambda.parent as? KtLabeledExpression) ?: lambda
        val argument = unwrapped.parent as? KtValueArgument
        val owner = argument?.parent?.let { if (it is KtValueArgumentList) it.parent else it }
        val call = owner as? KtCallExpression
        val callee = (call?.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
        return callee in COROUTINE_BUILDER_NAMES
    }

    private fun cancellationNamesIn(file: KtFile): Set<String> {
        val names = mutableSetOf(CANCELLATION_EXCEPTION)
        file.importDirectives.filter { !it.isAllUnder }.forEach { directive ->
            val fqName = directive.importedFqName?.asString() ?: return@forEach
            val importedName = directive.importedName?.asString()
                ?.let(KtPsiUtil::unquoteIdentifier) ?: return@forEach
            if (fqName == CANCELLATION_EXCEPTION || fqName.endsWith(".$CANCELLATION_EXCEPTION")) {
                names += importedName
            }
        }
        return names
    }

    private companion object {
        const val CANCELLATION_EXCEPTION = "CancellationException"

        val BROAD_EXCEPTION_TYPES = setOf(
            "Exception",
            "Throwable",
            "kotlin.Exception",
            "kotlin.Throwable",
            "java.lang.Exception",
            "java.lang.Throwable",
        )

        val CANCELLATION_GUARD_CALLS = setOf(
            "rethrowIfCancellationOrError",
            "ensureActive",
        )

        val COROUTINE_BUILDER_NAMES = setOf(
            "launch",
            "async",
            "withContext",
            "coroutineScope",
            "supervisorScope",
            "future",
        )
    }
}
