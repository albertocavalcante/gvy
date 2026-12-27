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
import org.jetbrains.kotlin.psi.KtPostfixExpression

/**
 * Reports uses of Kotlin's non-null assertion operator (`!!`).
 *
 * The pull-request `lint` gate runs detekt without type resolution (#2409), so built-in
 * `UnsafeCallOnNullableType` silently never fires there. This syntactic rule closes that gap in
 * production code: `!!` throws an uninformative `NullPointerException` when null instead of
 * handling nullability explicitly or documenting the invariant with `checkNotNull`/`requireNotNull`.
 *
 * Test and benchmark source sets are excluded in `tools/lint/detekt.yml`. Known limits are in
 * `tools/detekt-rules/README.md`.
 */
internal class NotNullAssertion(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "NotNullAssertion",
        severity = Severity.Defect,
        description = "Reports non-null assertion operator (`!!`) calls: built-in UnsafeCallOnNullableType " +
            "requires type resolution and does not run in CI (#2409).",
        debt = Debt.FIVE_MINS,
    )

    override fun visitPostfixExpression(expression: KtPostfixExpression) {
        super.visitPostfixExpression(expression)
        if (expression.operationToken != KtTokens.EXCLEXCL) return
        report(
            CodeSmell(
                issue,
                Entity.from(expression),
                "`${expression.firstLine()}` uses the non-null assertion operator `!!`, which throws an " +
                    "uninformative NullPointerException when null. Handle null explicitly with `?:`, `?.let`, " +
                    "`checkNotNull`, or `requireNotNull` (#2409).",
            ),
        )
    }
}
