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
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression

/**
 * Reports `runBlocking` calls in production code.
 *
 * `runBlocking` parks the calling thread until its coroutine completes, risking dispatcher thread starvation and
 * deadlocks when called on LSP, coroutine, or pooled worker threads. Production code should propagate `suspend`,
 * launch in a structured `CoroutineScope`, or use a non-blocking API (#2474).
 *
 * Test and benchmark source sets are excluded in `tools/lint/detekt.yml`. The few intentional process-boundary
 * sites (such as CLI entry points) carry a sanctioned `@Suppress("RunBlockingInProduction")` tracked in
 * `tools/ci/detekt-gvy-guard.test.mjs`.
 *
 * The rule is purely syntactic (PSI only) because the pull-request `lint` gate runs detekt without type resolution
 * (#2409). Qualified `kotlinx.coroutines.runBlocking` calls are read by PSI segment ([qualifiedName]), and import
 * aliases of `kotlinx.coroutines.runBlocking` are tracked per file. Known limits are in
 * `tools/detekt-rules/README.md`.
 */
internal class RunBlockingInProduction(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "RunBlockingInProduction",
        severity = Severity.Defect,
        description = "Reports `runBlocking` calls in production code that block caller threads and risk " +
            "dispatcher starvation (#2474).",
        debt = Debt.TWENTY_MINS,
    )

    private var bareNames: Set<String> = emptySet()

    override fun visitKtFile(file: KtFile) {
        bareNames = bareNamesIn(file)
        super.visitKtFile(file)
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val reportElement = matchedCall(expression) ?: return
        report(
            CodeSmell(
                issue,
                Entity.from(reportElement),
                "`${reportElement.firstLine()}` calls `runBlocking` in production code, which blocks the calling " +
                    "thread and can starve dispatcher pools. Make the caller `suspend`, launch in a structured " +
                    "`CoroutineScope`, or use a non-blocking API (#2474).",
            ),
        )
    }

    private fun matchedCall(call: KtCallExpression): KtExpression? {
        val callee = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
        val parent = call.parent
        return when {
            parent is KtSafeQualifiedExpression && parent.selectorExpression === call -> null
            parent is KtDotQualifiedExpression && parent.selectorExpression === call -> {
                val receiver = parent.receiverExpression.qualifiedName()
                if (receiver == COROUTINES_PACKAGE && callee == RUN_BLOCKING) parent else null
            }
            callee in bareNames -> call
            else -> null
        }
    }

    private fun bareNamesIn(file: KtFile): Set<String> {
        val names = mutableSetOf(RUN_BLOCKING)
        var importsOtherRunBlocking = false
        file.importDirectives.filter { !it.isAllUnder }.forEach { directive ->
            val fqName = directive.importedFqName?.asString() ?: return@forEach
            val importedName = directive.importedName?.asString()?.let(KtPsiUtil::unquoteIdentifier) ?: return@forEach
            if (fqName == QUALIFIED_RUN_BLOCKING) {
                names += importedName
            } else if (importedName == RUN_BLOCKING) {
                importsOtherRunBlocking = true
            }
        }
        if (importsOtherRunBlocking) names.remove(RUN_BLOCKING)
        return names
    }

    private companion object {
        const val COROUTINES_PACKAGE = "kotlinx.coroutines"
        const val RUN_BLOCKING = "runBlocking"
        const val QUALIFIED_RUN_BLOCKING = "$COROUTINES_PACKAGE.$RUN_BLOCKING"
    }
}
