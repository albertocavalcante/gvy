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
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Reports `GlobalScope` references in production code.
 *
 * `GlobalScope` launches unstructured coroutines that are not tied to any component lifecycle, leading to
 * leaked background work, uncancelled requests, and races during shutdown (#2474). Inject a structured
 * `CoroutineScope` or make the caller `suspend`.
 *
 * The rule is purely syntactic (PSI only) because the pull-request `lint` gate runs detekt without type
 * resolution (#2409). Qualified `kotlinx.coroutines.GlobalScope` references are read by PSI segment
 * ([qualifiedName]), and import aliases of `kotlinx.coroutines.GlobalScope` are tracked per file. Test and
 * benchmark source sets are excluded in `tools/lint/detekt.yml`. Known limits are in
 * `tools/detekt-rules/README.md`.
 */
internal class GlobalScopeUsage(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "GlobalScopeUsage",
        severity = Severity.Defect,
        description = "Reports `GlobalScope` usages in production code that launch unstructured coroutines " +
            "outside any lifecycle (#2474).",
        debt = Debt.TWENTY_MINS,
    )

    private var bareNames: Set<String> = emptySet()

    override fun visitKtFile(file: KtFile) {
        bareNames = bareNamesIn(file)
        super.visitKtFile(file)
    }

    override fun visitImportDirective(importDirective: KtImportDirective) {
        // Imports are inspected in bareNamesIn; do not report the import statement itself.
    }

    override fun visitPackageDirective(directive: KtPackageDirective) {
        // Package declarations never reference GlobalScope.
    }

    override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
        super.visitSimpleNameExpression(expression)
        val nameReference = expression as? KtNameReferenceExpression ?: return
        val reportElement = matchedReference(nameReference) ?: return
        report(
            CodeSmell(
                issue,
                Entity.from(reportElement),
                "`${reportElement.firstLine()}` references `GlobalScope`, launching unstructured coroutines " +
                    "that can outlive component lifecycles. Inject a structured `CoroutineScope` or make the " +
                    "caller `suspend` (#2474).",
            ),
        )
    }

    private fun matchedReference(expression: KtNameReferenceExpression): KtElement? {
        val name = expression.getReferencedName()
        return when (val parent = expression.parent) {
            is KtSafeQualifiedExpression -> expression.takeIf {
                parent.selectorExpression !== expression && name in bareNames
            }
            is KtDotQualifiedExpression -> matchedDotQualified(parent, expression, name)
            is KtUserType -> matchedUserType(parent, name)
            is KtCallExpression -> expression.takeIf {
                parent.calleeExpression !== expression && name in bareNames
            }
            else -> expression.takeIf { name in bareNames }
        }
    }

    private fun matchedDotQualified(
        parent: KtDotQualifiedExpression,
        expression: KtNameReferenceExpression,
        name: String,
    ): KtElement? = if (parent.selectorExpression === expression) {
        val receiver = parent.receiverExpression.qualifiedName()
        parent.takeIf { receiver == COROUTINES_PACKAGE && name == GLOBAL_SCOPE }
    } else {
        expression.takeIf { name in bareNames }
    }

    private fun matchedUserType(parent: KtUserType, name: String): KtElement? {
        val qualifier = parent.qualifier?.qualifiedName()
        return when {
            qualifier == null -> parent.takeIf { name in bareNames }
            qualifier == COROUTINES_PACKAGE && name == GLOBAL_SCOPE -> parent
            else -> null
        }
    }

    private fun bareNamesIn(file: KtFile): Set<String> {
        val names = mutableSetOf(GLOBAL_SCOPE)
        var importsOtherGlobalScope = false
        file.importDirectives.filter { !it.isAllUnder }.forEach { directive ->
            val fqName = directive.importedFqName?.asString() ?: return@forEach
            val importedName = directive.importedName?.asString()
                ?.let(KtPsiUtil::unquoteIdentifier) ?: return@forEach
            if (fqName == QUALIFIED_GLOBAL_SCOPE) {
                names += importedName
            } else if (importedName == GLOBAL_SCOPE) {
                importsOtherGlobalScope = true
            }
        }
        if (importsOtherGlobalScope) names.remove(GLOBAL_SCOPE)
        return names
    }

    private companion object {
        const val COROUTINES_PACKAGE = "kotlinx.coroutines"
        const val GLOBAL_SCOPE = "GlobalScope"
        const val QUALIFIED_GLOBAL_SCOPE = "$COROUTINES_PACKAGE.$GLOBAL_SCOPE"
    }
}
