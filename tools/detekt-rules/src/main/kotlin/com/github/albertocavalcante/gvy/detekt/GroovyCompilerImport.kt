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
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Reports uses of the bundled Groovy compiler packages (`org.codehaus.groovy` and `org.apache.groovy`) outside the
 * designated adapter modules (`:parser:native` and `:semantics-native`) and test sources (#2880, #2881).
 *
 * Detection is purely syntactic (PSI only) because the pull-request `lint` gate runs detekt without type resolution
 * (#2409). Both imports (including star imports, aliases and subpackages) and qualified types or expressions are
 * reported. Names are read by PSI segment ([qualifiedName]), so backticks, comments and line breaks inside a name do
 * not hide it, and a longer package prefix such as `org.codehaus.groovylsp` is not reported.
 *
 * Existing non-adapter violations live in per-module `detekt-baseline.xml` files with ratchet ceilings enforced by
 * `tools/ci/detekt-gvy-guard.test.mjs`, so new coupled imports fail `lint` immediately while migrated modules burn
 * their baselines down.
 */
internal class GroovyCompilerImport(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "GroovyCompilerImport",
        severity = Severity.Maintainability,
        description = "Reports org.codehaus.groovy and org.apache.groovy uses outside adapter modules (#2880).",
        debt = Debt.TEN_MINS,
    )

    override fun visitPackageDirective(directive: KtPackageDirective) {
        // Package declarations are not compiler uses; do not walk their dot-qualified path.
    }

    override fun visitImportDirective(importDirective: KtImportDirective) {
        // No `super` call: the import path is itself a qualified expression and is reported once here.
        val imported = importDirective.importedFqName?.asString() ?: return
        if (!isForbiddenPackage(imported)) return
        val name = if (importDirective.isAllUnder) "$imported.*" else imported
        reportAt(importDirective, name)
    }

    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        if (expression.isDeferredToParent()) return
        val receiver = expression.receiverExpression.qualifiedName()?.takeIf(::isForbiddenPackage) ?: return
        val selector = expression.selectorName() ?: return
        reportAt(expression, "$receiver.$selector")
    }

    override fun visitUserType(type: KtUserType) {
        super.visitUserType(type)
        // Only inspect the outermost KtUserType in a qualified type chain so `org.codehaus.groovy.ast.ClassNode` is
        // reported once, not again for each package qualifier segment.
        if (type.parent is KtUserType) return
        val qualifier = type.qualifier?.qualifiedName() ?: return
        if (!isForbiddenPackage(qualifier)) return
        val name = type.qualifiedName() ?: return
        reportAt(type, name)
    }

    /**
     * Inner prefix chains (e.g. `org.codehaus.groovy.control.Phases` inside `...Phases.CONVERSION`) defer to the
     * enclosing qualified expression so the full reference is reported once.
     */
    private fun KtDotQualifiedExpression.isDeferredToParent(): Boolean {
        val parent = parent as? KtDotQualifiedExpression ?: return false
        val isReceiver = parent.receiverExpression === this
        return isReceiver && qualifiedName() != null && parent.selectorName() != null
    }

    private fun KtDotQualifiedExpression.selectorName(): String? =
        ((selectorExpression as? KtCallExpression)?.calleeExpression ?: selectorExpression)?.qualifiedName()

    private fun isForbiddenPackage(name: String): Boolean =
        FORBIDDEN_PREFIXES.any { prefix -> name == prefix || name.startsWith("$prefix.") }

    private fun reportAt(element: PsiElement, name: String) {
        val message = "`$name` couples this module to the bundled Groovy compiler. " +
            "Route through :parser:api or keep compiler-specific code in :parser:native or :semantics-native (#2880)."
        report(CodeSmell(issue, Entity.from(element), message))
    }

    private companion object {
        val FORBIDDEN_PREFIXES = listOf("org.codehaus.groovy", "org.apache.groovy")
    }
}
