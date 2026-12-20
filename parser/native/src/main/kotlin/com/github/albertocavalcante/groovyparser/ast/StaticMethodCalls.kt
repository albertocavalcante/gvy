// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression

/** True when this node is a compiler-rewritten [StaticMethodCallExpression]. */
fun ASTNode.isStaticMethodCall(): Boolean = this is StaticMethodCallExpression

/** Returns the called method name when this node is a [StaticMethodCallExpression], or null otherwise. */
fun ASTNode.staticMethodCallName(): String? = (this as? StaticMethodCallExpression)?.method?.takeIf { it.isNotEmpty() }

/**
 * The source spellings of a static call to a declaration in this module. Groovy replaces an imported
 * alias with the declared method name when rewriting the call AST.
 */
fun ASTNode.staticMethodCallSourceNames(allowAliases: Boolean): Set<String> {
    val call = this as? StaticMethodCallExpression ?: return emptySet()
    val name = call.staticMethodCallName() ?: return emptySet()
    val owner = call.ownerType ?: return setOf(name)
    if (!allowAliases) return setOf(name)
    val aliases = owner.module?.staticImports.orEmpty().filterValues {
        it.fieldName == name && it.className == owner.name
    }.keys
    return setOf(name) + aliases
}
