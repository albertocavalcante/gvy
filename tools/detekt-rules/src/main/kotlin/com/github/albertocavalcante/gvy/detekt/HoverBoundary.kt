// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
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
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Enforces hover architecture guardrails (#3491):
 * 1. Strategies in `providers.hover.strategies` (and subpackages) must return `HoverModel?` and never couple to
 *    `org.eclipse.lsp4j.Hover`, `org.eclipse.lsp4j.MarkupContent`, or the Markdown DSL (`MarkdownBuilder`, `markdown`).
 * 2. Production hover code in `providers.hover` (and subpackages) must not trigger user class loading or static
 *    initializers via `Class.forName(...)`, `.getTypeClass()`, `.typeClass`, `ClassHelper.make*` with a class
 *    reference (`::class.java`, `.javaClass`, or `Class.forName(...)`), static member imports of those functions, or
 *    callable references to them (`::getTypeClass`, `Class::forName`, `ClassHelper::make*`).
 *
 * Detection is purely syntactic (PSI only) because the pull-request `lint` gate runs detekt without type resolution
 * (#2409). Dotted names and aliases are read by PSI segment through `PsiNames.kt`.
 */
internal class HoverBoundary(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "HoverBoundary",
        severity = Severity.Maintainability,
        description = "Reports LSP hover transport or raw Markdown in hover strategies " +
            "and class loading in hover (#3491).",
        debt = Debt.TEN_MINS,
    )

    private var inHoverPackage = false
    private var inStrategiesPackage = false
    private var imports = ImportBindings()

    override fun visitKtFile(file: KtFile) {
        val pkg = file.packageFqName.asString()
        inHoverPackage = matchesPackage(pkg, HOVER_PACKAGE)
        inStrategiesPackage = matchesPackage(pkg, STRATEGIES_PACKAGE)
        if (!inHoverPackage) return

        imports = collectFileImports(file)
        super.visitKtFile(file)
    }

    override fun visitPackageDirective(directive: KtPackageDirective) {
        // Package declarations are not symbol references.
    }

    override fun visitImportDirective(importDirective: KtImportDirective) {
        // No `super` call: the import path is itself a qualified expression and is reported once here.
        if (!inStrategiesPackage) return
        val imported = importDirective.importedFqName?.asString() ?: return
        when {
            importDirective.isAllUnder && imported == MARKDOWN_DSL_PACKAGE ->
                reportStrategyCoupling(importDirective, "$imported.*")
            imported in FORBIDDEN_STRATEGY_SYMBOLS ->
                reportStrategyCoupling(importDirective, imported)
        }
    }

    override fun visitUserType(type: KtUserType) {
        super.visitUserType(type)
        if (!inStrategiesPackage || type.parent is KtUserType) return
        val name = type.qualifiedName() ?: return
        if (name in FORBIDDEN_STRATEGY_TYPES) {
            reportStrategyCoupling(type, name)
        }
    }

    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        if (inStrategiesPackage && !expression.isDeferredToParent()) {
            val receiver = expression.receiverExpression.qualifiedName()
            val selector = expression.selectorName()
            if (receiver != null && selector != null) {
                val fullName = "$receiver.$selector"
                if (fullName in FORBIDDEN_STRATEGY_SYMBOLS) {
                    reportStrategyCoupling(expression, fullName)
                }
            }
        }
        checkQualifiedAccess(expression.receiverExpression, expression.selectorExpression, expression)
    }

    override fun visitSafeQualifiedExpression(expression: KtSafeQualifiedExpression) {
        super.visitSafeQualifiedExpression(expression)
        checkQualifiedAccess(expression.receiverExpression, expression.selectorExpression, expression)
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if ((expression.parent as? KtQualifiedExpression)?.selectorExpression === expression) return
        val callee = expression.calleeExpression?.qualifiedName() ?: return
        when {
            callee in imports.forNameFunctions -> reportClassLoading(expression, callee)
            callee in imports.makeFunctions && hasClassReferenceArg(expression, imports) ->
                reportClassLoading(expression, callee)
        }
    }

    override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
        super.visitCallableReferenceExpression(expression)
        val callableName = expression.callableReference.getReferencedName()
        val receiverName = expression.receiverExpression?.qualifiedName()
        when {
            callableName == "getTypeClass" || callableName == "typeClass" ->
                reportClassLoading(expression, "::$callableName")
            callableName == "forName" && imports.isJavaClassReceiver(receiverName) ->
                reportClassLoading(expression, "$receiverName::forName")
            callableName in CLASS_HELPER_MAKE_METHODS && imports.isClassHelperReceiver(receiverName) ->
                reportClassLoading(expression, "$receiverName::$callableName")
            receiverName == null &&
                (callableName in imports.forNameFunctions || callableName in imports.makeFunctions) ->
                reportClassLoading(expression, "::$callableName")
        }
    }

    private fun checkQualifiedAccess(receiver: KtExpression, selector: KtExpression?, element: PsiElement) {
        if (selector?.qualifiedName() == "typeClass") {
            reportClassLoading(element, "typeClass")
            return
        }
        val call = selector as? KtCallExpression ?: return
        val callee = call.calleeExpression?.qualifiedName() ?: return
        val receiverName = receiver.qualifiedName()
        when {
            callee == "getTypeClass" -> reportClassLoading(element, "getTypeClass()")
            callee == "forName" && imports.isJavaClassReceiver(receiverName) ->
                reportClassLoading(element, "$receiverName.forName")
            callee in CLASS_HELPER_MAKE_METHODS &&
                imports.isClassHelperReceiver(receiverName) &&
                hasClassReferenceArg(call, imports) ->
                reportClassLoading(element, "$receiverName.$callee")
        }
    }

    private fun reportStrategyCoupling(element: PsiElement, name: String) {
        val message = "`$name` couples a hover strategy to LSP transport or raw Markdown. " +
            "Return HoverModel? from strategies and render once in HoverProvider (#3491)."
        report(CodeSmell(issue, Entity.from(element), message))
    }

    private fun reportClassLoading(element: PsiElement, code: String) {
        val message = "`$code` loads or initializes user classes on the hover path. " +
            "Use ClassFileClassNodes or ClassHelper.make(String) instead (#3491)."
        report(CodeSmell(issue, Entity.from(element), message))
    }
}

private const val HOVER_PACKAGE = "com.github.albertocavalcante.gvy.gls.providers.hover"
private const val STRATEGIES_PACKAGE = "com.github.albertocavalcante.gvy.gls.providers.hover.strategies"
private const val MARKDOWN_DSL_PACKAGE = "com.github.albertocavalcante.groovylsp.markdown.dsl"
private const val CLASS_HELPER_FQN = "org.codehaus.groovy.ast.ClassHelper"
private const val JAVA_CLASS_FQN = "java.lang.Class"

private val DEFAULT_CLASS_HELPER_NAMES = setOf("ClassHelper")
private val DEFAULT_JAVA_CLASS_NAMES = setOf("Class")
private val CLASS_LITERAL_JAVA_PROPS = setOf("java", "javaObjectType", "javaPrimitiveType")
private val CLASS_HELPER_MAKE_METHODS = setOf("make", "makeWithoutCaching", "makeCached")
private val CLASS_HELPER_MAKE_FQNS = CLASS_HELPER_MAKE_METHODS.map { "$CLASS_HELPER_FQN.$it" }.toSet()

private val FORBIDDEN_STRATEGY_TYPES = setOf(
    "org.eclipse.lsp4j.Hover",
    "org.eclipse.lsp4j.MarkupContent",
    "$MARKDOWN_DSL_PACKAGE.MarkdownBuilder",
)
private val FORBIDDEN_STRATEGY_SYMBOLS = FORBIDDEN_STRATEGY_TYPES + setOf(
    "$MARKDOWN_DSL_PACKAGE.markdown",
)

private data class ImportBindings(
    val classHelperAliases: Set<String> = DEFAULT_CLASS_HELPER_NAMES,
    val javaClassAliases: Set<String> = DEFAULT_JAVA_CLASS_NAMES,
    val forNameFunctions: Set<String> = emptySet(),
    val makeFunctions: Set<String> = emptySet(),
) {
    fun isJavaClassReceiver(name: String?): Boolean =
        name != null && (name == JAVA_CLASS_FQN || name in javaClassAliases)

    fun isClassHelperReceiver(name: String?): Boolean =
        name != null && (name == CLASS_HELPER_FQN || name in classHelperAliases)
}

private class ImportBindingsBuilder {
    val helperNames = DEFAULT_CLASS_HELPER_NAMES.toMutableSet()
    val classNames = DEFAULT_JAVA_CLASS_NAMES.toMutableSet()
    val forNameNames = mutableSetOf<String>()
    val makeNames = mutableSetOf<String>()

    fun record(directive: KtImportDirective) {
        val fqName = directive.importedFqName?.asString() ?: return
        val localName = directive.aliasName ?: fqName.substringAfterLast('.')
        helperNames.recordTypeImport(fqName, localName, directive.isAllUnder, CLASS_HELPER_FQN)
        classNames.recordTypeImport(fqName, localName, directive.isAllUnder, JAVA_CLASS_FQN)
        if (!directive.isAllUnder) {
            if (fqName == "$JAVA_CLASS_FQN.forName") forNameNames += localName
            if (fqName in CLASS_HELPER_MAKE_FQNS) makeNames += localName
        }
    }

    fun build(): ImportBindings = ImportBindings(helperNames, classNames, forNameNames, makeNames)

    private fun MutableSet<String>.recordTypeImport(
        fqName: String,
        localName: String,
        isAllUnder: Boolean,
        targetFqn: String,
    ) {
        if (fqName == targetFqn) {
            this += localName
        } else if (!isAllUnder && localName == targetFqn.substringAfterLast('.')) {
            this -= localName
        }
    }
}

private fun collectFileImports(file: KtFile): ImportBindings {
    val builder = ImportBindingsBuilder()
    file.importDirectives.forEach(builder::record)
    return builder.build()
}

private fun hasClassReferenceArg(call: KtCallExpression, imports: ImportBindings): Boolean =
    call.valueArguments.any { isClassReferenceExpression(it.getArgumentExpression(), imports) }

private fun isClassReferenceExpression(expression: KtExpression?, imports: ImportBindings): Boolean {
    var current = expression
    while (current is KtParenthesizedExpression) current = current.expression
    return when (current) {
        is KtDotQualifiedExpression -> {
            val selectorName = current.selectorExpression?.qualifiedName()
            val isClassLiteralJava = current.receiverExpression is KtClassLiteralExpression &&
                selectorName in CLASS_LITERAL_JAVA_PROPS
            isClassLiteralJava || selectorName == "javaClass" || isClassForNameCall(current, imports)
        }
        is KtSafeQualifiedExpression -> current.selectorExpression?.qualifiedName() == "javaClass"
        is KtCallExpression -> current.calleeExpression?.qualifiedName() in imports.forNameFunctions
        else -> false
    }
}

private fun isClassForNameCall(expression: KtDotQualifiedExpression, imports: ImportBindings): Boolean {
    val call = expression.selectorExpression as? KtCallExpression ?: return false
    return call.calleeExpression?.qualifiedName() == "forName" &&
        imports.isJavaClassReceiver(expression.receiverExpression.qualifiedName())
}

private fun KtDotQualifiedExpression.isDeferredToParent(): Boolean {
    val parent = parent as? KtDotQualifiedExpression ?: return false
    val isReceiver = parent.receiverExpression === this
    return isReceiver && qualifiedName() != null && parent.selectorName() != null
}

private fun KtDotQualifiedExpression.selectorName(): String? =
    ((selectorExpression as? KtCallExpression)?.calleeExpression ?: selectorExpression)?.qualifiedName()

private fun matchesPackage(actual: String, target: String): Boolean = actual == target || actual.startsWith("$target.")
