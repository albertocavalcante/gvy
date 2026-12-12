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
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtUserType

/** The cycle-safe walkers have one implementation. The old parser-native API only forwards to it. */
internal class ClassHierarchyCopy(config: Config = Config.empty) : Rule(config) {
    override val issue = Issue(
        id = "ClassHierarchyCopy",
        severity = Severity.Maintainability,
        description = "Reports copies of the shared ClassNode hierarchy extensions outside :parser:api (#2390).",
        debt = Debt.TEN_MINS,
    )

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        val name = function.name ?: return
        if (name !in hierarchyNames || !function.extendsClassNode()) return

        val entity = Entity.atName(function)
        val path = entity.location.filePath.absolutePath
        if (path.endsWith(OWNER) || (path.endsWith(FACADE) && function.forwardsToShared(name))) return

        report(
            CodeSmell(
                issue,
                entity,
                "`$name` duplicates a shared ClassNode hierarchy helper. " +
                    "Depend on :parser:api and import $SHARED_PACKAGE.$name (#2390).",
            ),
        )
    }

    private fun KtNamedFunction.extendsClassNode(): Boolean {
        val type = receiverTypeReference?.typeElement
        val receiver = (type as? KtNullableType)?.innerType ?: type
        val spelling = (receiver as? KtUserType)?.qualifiedName() ?: return false
        if (spelling == CLASS_NODE) return true

        val imports = containingKtFile.importDirectives
        val direct = imports.firstOrNull {
            it.importedName?.asString()?.let(KtPsiUtil::unquoteIdentifier) == spelling
        }
        return when {
            direct != null -> direct.importedFqName?.asString() == CLASS_NODE
            spelling != "ClassNode" -> false
            else -> imports.any { it.isAllUnder && it.importedFqName?.asString() == GROOVY_AST }
        }
    }

    private fun KtNamedFunction.forwardsToShared(helper: String): Boolean {
        val call = bodyExpression as? KtCallExpression ?: return false
        val callee = call.calleeExpression?.qualifiedName() ?: return false
        val arguments = call.valueArguments.map { it.getArgumentExpression()?.qualifiedName() }
        return isTopLevel && arguments == valueParameters.map { it.name } && containingKtFile.importDirectives.any {
            it.importedFqName?.asString() == "$SHARED_PACKAGE.$helper" && it.aliasName == callee
        }
    }

    private companion object {
        const val GROOVY_AST = "org.codehaus.groovy.ast"
        const val CLASS_NODE = "$GROOVY_AST.ClassNode"
        const val SHARED_PACKAGE = "com.github.albertocavalcante.groovyparser.api.internal.ast"
        const val PARSER_PATH = "src/main/kotlin/com/github/albertocavalcante/groovyparser"
        const val OWNER = "parser/api/$PARSER_PATH/api/internal/ast/ClassHierarchySafety.kt"
        const val FACADE = "parser/native/$PARSER_PATH/ast/ClassNodeExtensions.kt"
        val hierarchyNames = setOf(
            "superClassChain",
            "hasCyclicSuperClassChain",
            "isDerivedFromSafe",
            "isScriptSafe",
            "findFieldSafe",
            "methodsSafe",
            "implementsInterfaceSafe",
            "implementsInterfaceChecked",
            "isDerivedFromChecked",
            "isSubtypeChecked",
            "allInterfacesChecked",
        )
    }
}
