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
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtValueArgument

/**
 * Reports `java.io.InputStreamReader`, `OutputStreamWriter`, `FileReader`, and `FileWriter` constructor calls
 * that omit an explicit `Charset`.
 *
 * Without an explicit `Charset`, these constructors rely on the JVM default encoding (which varies across OSes
 * and JDK versions). Pass `Charsets.UTF_8` (or `StandardCharsets.UTF_8`) explicitly (#2409).
 *
 * The rule is purely syntactic (PSI only) because the pull-request `lint` gate runs detekt without type resolution
 * (#2409). Qualified `java.io.*` calls are read by PSI segment ([qualifiedName]), and import aliases of `java.io.*`
 * classes are tracked per file. When a file explicitly imports a class with the same simple name from another
 * package, the unqualified name refers to that class and is not reported. Known limits are in
 * `tools/detekt-rules/README.md`.
 */
internal class ImplicitPlatformCharset(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "ImplicitPlatformCharset",
        severity = Severity.Defect,
        description = "Reports `InputStreamReader`, `OutputStreamWriter`, `FileReader`, and `FileWriter` calls " +
            "that omit an explicit Charset (#2409).",
        debt = Debt.FIVE_MINS,
    )

    private var bareTargets: Map<String, String> = emptyMap()

    override fun visitKtFile(file: KtFile) {
        bareTargets = bareTargetsIn(file)
        super.visitKtFile(file)
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val target = matchedTarget(expression) ?: return
        if (!omitsCharset(target.simpleName, expression.lambdaArguments, expression.valueArguments)) return
        reportFinding(target)
    }

    override fun visitSuperTypeCallEntry(call: KtSuperTypeCallEntry) {
        super.visitSuperTypeCallEntry(call)
        val target = matchedSuperTypeTarget(call) ?: return
        if (!omitsCharset(target.simpleName, call.lambdaArguments, call.valueArguments)) return
        reportFinding(target)
    }

    private fun reportFinding(target: MatchedTarget) {
        report(
            CodeSmell(
                issue,
                Entity.from(target.reportElement),
                "`${target.reportElement.firstLine()}` constructs `${target.simpleName}` without an explicit " +
                    "`Charset`, relying on the JVM default encoding. Pass `Charsets.UTF_8` or " +
                    "`StandardCharsets.UTF_8` explicitly (#2409).",
            ),
        )
    }

    private class MatchedTarget(val simpleName: String, val reportElement: KtElement)

    private fun matchedTarget(call: KtCallExpression): MatchedTarget? {
        val callee = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
        val parent = call.parent
        return when {
            parent is KtSafeQualifiedExpression && parent.selectorExpression === call -> null
            parent is KtDotQualifiedExpression && parent.selectorExpression === call -> {
                val receiver = parent.receiverExpression.qualifiedName()
                if (receiver == JAVA_IO_PACKAGE && callee in STREAM_CONSTRUCTORS) {
                    MatchedTarget(callee, parent)
                } else {
                    null
                }
            }
            else -> bareTargets[callee]?.let { MatchedTarget(it, call) }
        }
    }

    private fun matchedSuperTypeTarget(call: KtSuperTypeCallEntry): MatchedTarget? {
        val userType = call.typeReference?.typeElement as? KtUserType ?: return null
        val simple = userType.referencedName?.let(KtPsiUtil::unquoteIdentifier) ?: return null
        val qualifier = userType.qualifier?.qualifiedTypeName()
        return when {
            qualifier == null -> bareTargets[simple]?.let { MatchedTarget(it, call) }
            qualifier == JAVA_IO_PACKAGE && simple in STREAM_CONSTRUCTORS -> MatchedTarget(simple, call)
            else -> null
        }
    }

    private fun KtUserType.qualifiedTypeName(): String? {
        val parts = mutableListOf<String>()
        var current: KtUserType? = this
        while (current != null) {
            val name = current.referencedName?.let(KtPsiUtil::unquoteIdentifier) ?: return null
            parts += name
            current = current.qualifier
        }
        return parts.asReversed().joinToString(".")
    }

    private fun omitsCharset(
        simpleName: String,
        lambdaArguments: List<KtLambdaArgument>,
        args: List<KtValueArgument>,
    ): Boolean {
        if (lambdaArguments.isNotEmpty()) return false
        if (args.size == 1) return true
        // `FileWriter(file, true|false)` has 2 arguments and still omits the Charset.
        if (simpleName == "FileWriter" && args.size == 2) {
            val second = KtPsiUtil.deparenthesize(args[1].getArgumentExpression()) as? KtConstantExpression
            return second?.text == "true" || second?.text == "false"
        }
        return false
    }

    private fun bareTargetsIn(file: KtFile): Map<String, String> {
        val targets = STREAM_CONSTRUCTORS.associateWith { it }.toMutableMap()
        file.importDirectives.filter { !it.isAllUnder }.forEach { directive ->
            val fqName = directive.importedFqName?.asString() ?: return@forEach
            val importedName = directive.importedName?.asString()?.let(KtPsiUtil::unquoteIdentifier) ?: return@forEach
            val javaIoSimple = fqName.removePrefix("$JAVA_IO_PACKAGE.").takeIf {
                fqName.startsWith("$JAVA_IO_PACKAGE.")
            }
            if (javaIoSimple != null && javaIoSimple in STREAM_CONSTRUCTORS) {
                targets[importedName] = javaIoSimple
            } else if (importedName in STREAM_CONSTRUCTORS) {
                targets.remove(importedName)
            }
        }
        return targets
    }

    private companion object {
        const val JAVA_IO_PACKAGE = "java.io"
        val STREAM_CONSTRUCTORS = setOf("InputStreamReader", "OutputStreamWriter", "FileReader", "FileWriter")
    }
}
