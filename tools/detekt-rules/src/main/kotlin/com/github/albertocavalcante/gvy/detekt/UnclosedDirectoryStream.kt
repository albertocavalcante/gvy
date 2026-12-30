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
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression

/**
 * Reports `java.nio.file.Files.list`, `Files.walk`, `Files.lines`, and `Files.find` calls whose returned
 * `Stream` is not immediately closed with `.use { ... }`.
 *
 * These Java NIO methods open OS directory handles or file descriptors that stay open until the returned
 * `Stream` is closed; terminal operations such as `.toList()` or `.forEach { ... }` do not close it (#2409).
 *
 * The rule is purely syntactic (PSI only) because the pull-request `lint` gate runs detekt without type
 * resolution (#2409). Qualified `java.nio.file.Files.*` calls are read by PSI segment ([qualifiedName]), and
 * import aliases of `java.nio.file.Files` or its stream methods are tracked per file. Test and benchmark source
 * sets are excluded in `tools/lint/detekt.yml`. Known limits are in `tools/detekt-rules/README.md`.
 */
internal class UnclosedDirectoryStream(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "UnclosedDirectoryStream",
        severity = Severity.Defect,
        description = "Reports `Files.list`, `Files.walk`, `Files.lines`, and `Files.find` calls whose " +
            "returned `Stream` is not closed with `.use { ... }` (#2409).",
        debt = Debt.FIVE_MINS,
    )

    private var filesClassNames: Set<String> = setOf(FILES_SIMPLE_NAME)
    private var bareStreamMethods: Map<String, String> = emptyMap()

    override fun visitKtFile(file: KtFile) {
        collectImports(file)
        super.visitKtFile(file)
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val target = matchedTarget(expression) ?: return
        if (isClosedWithUse(target.reportElement)) return
        reportFinding(target)
    }

    private fun reportFinding(target: MatchedTarget) {
        report(
            CodeSmell(
                issue,
                Entity.from(target.reportElement),
                "`${target.reportElement.firstLine()}` opens a `Files.${target.methodName}` stream without " +
                    "closing it via `.use { ... }`, which can leak OS file descriptors. Wrap the returned " +
                    "stream with `.use { ... }` (#2409).",
            ),
        )
    }

    private class MatchedTarget(val methodName: String, val reportElement: KtExpression)

    private fun matchedTarget(call: KtCallExpression): MatchedTarget? {
        val callee = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
        val parent = call.parent
        return when {
            parent is KtSafeQualifiedExpression && parent.selectorExpression === call -> null
            parent is KtDotQualifiedExpression && parent.selectorExpression === call -> {
                val receiver = parent.receiverExpression.qualifiedName()
                val isFilesReceiver = receiver == JAVA_NIO_FILES || receiver in filesClassNames
                if (callee in STREAM_METHODS && isFilesReceiver) MatchedTarget(callee, parent) else null
            }
            else -> bareStreamMethods[callee]?.let { MatchedTarget(it, call) }
        }
    }

    private fun isClosedWithUse(expression: KtExpression): Boolean {
        val unwrapped = generateSequence<PsiElement>(expression) {
            it.parent as? KtParenthesizedExpression
        }.last()
        val qualified = unwrapped.parent as? KtQualifiedExpression
        val isReceiver = qualified != null && qualified.receiverExpression === unwrapped
        val selector = if (isReceiver) qualified.selectorExpression as? KtCallExpression else null
        val methodName = (selector?.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
        return methodName == USE_METHOD
    }

    private fun collectImports(file: KtFile) {
        val classes = mutableSetOf(FILES_SIMPLE_NAME)
        val methods = mutableMapOf<String, String>()
        file.importDirectives.filter { !it.isAllUnder }.forEach { directive ->
            val fqName = directive.importedFqName?.asString() ?: return@forEach
            val importedName = directive.importedName?.asString()
                ?.let(KtPsiUtil::unquoteIdentifier) ?: return@forEach
            when {
                fqName == JAVA_NIO_FILES -> classes += importedName
                fqName.startsWith("$JAVA_NIO_FILES.") -> {
                    val member = fqName.removePrefix("$JAVA_NIO_FILES.")
                    if (member in STREAM_METHODS) methods[importedName] = member
                }
                importedName == FILES_SIMPLE_NAME -> classes.remove(FILES_SIMPLE_NAME)
            }
        }
        filesClassNames = classes
        bareStreamMethods = methods
    }

    private companion object {
        const val FILES_SIMPLE_NAME = "Files"
        const val JAVA_NIO_FILES = "java.nio.file.Files"
        const val USE_METHOD = "use"
        val STREAM_METHODS = setOf("list", "walk", "lines", "find")
    }
}
