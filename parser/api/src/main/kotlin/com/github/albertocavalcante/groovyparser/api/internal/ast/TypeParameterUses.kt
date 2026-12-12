// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/*
 * INTERNAL TO GVY - NOT PUBLIC API. See ClassHierarchySafety.kt.
 */

package com.github.albertocavalcante.groovyparser.api.internal.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression

/**
 * Whether [node] is a class literal or constructor call (`T.class`, `T.foo()`, `new T()`, the right side of
 * `x instanceof T`) whose type is a type parameter. The compiler gives such a type a placeholder that redirects to the
 * parameter's bound, which may be a class spelled the same, but the use is the parameter's, never the bound class's:
 * the one rule every consumer of "a use of class C" (the reference scan, the semantic index) shares.
 */
fun isTypedByTypeParameter(node: ASTNode): Boolean = when (node) {
    is ClassExpression -> node.type.isGenericsPlaceHolder
    is ConstructorCallExpression -> node.type.isGenericsPlaceHolder
    else -> false
}

/**
 * A parameter spans both the type and the variable. Return only a separately positioned source type use.
 * Its redirect identifies the declaration but carries the wrong coordinates for testing the cursor. A placeholder
 * redirects to its bound, and a compound type can contain several names that need separate token ranges.
 */
fun Parameter.sourceTypeUse(): ClassNode? {
    val use = originType
    if (ClassHelper.isCachedType(use) || use.isGenericsPlaceHolder || use.isCompoundType()) {
        return null
    }
    val target = use.redirect()
    if (target.outerClass != null || use.unresolvedName != target.nameWithoutPackage) return null
    return use.takeIf { it !== target && target.isPrimaryClassNode && it.hasTypePosition() }
}

private fun ClassNode.isCompoundType() = isArray || !genericsTypes.isNullOrEmpty()

private fun ClassNode.hasTypePosition(): Boolean {
    val singleLine = lineNumber > 0 && lineNumber == lastLineNumber
    return singleLine && columnNumber > 0 && lastColumnNumber > columnNumber
}
