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

private const val MAX_SIMPLE_TYPE_DEPTH = 8

/**
 * Formats a Groovy [ClassNode] into a concise source-level type name preserving nested generic arguments,
 * wildcards (`?`, `? extends T`, `? super T`), and arrays, bounded at [maxDepth] to terminate safely on
 * cyclic or pathologically deep ASTs.
 */
fun ClassNode.formatSimpleType(maxDepth: Int = MAX_SIMPLE_TYPE_DEPTH): String = formatSimpleTypeAt(maxDepth, depth = 0)

private fun ClassNode.formatSimpleTypeAt(maxDepth: Int, depth: Int): String = when {
    depth >= maxDepth -> nameWithoutPackage
    isArray -> "${componentType.formatSimpleTypeAt(maxDepth, depth + 1)}[]"
    isGenericsPlaceHolder -> unresolvedName?.takeIf { it.isNotBlank() } ?: nameWithoutPackage
    genericsTypes.isNullOrEmpty() -> nameWithoutPackage
    else -> {
        val formattedArgs = genericsTypes.joinToString(", ") { gt ->
            when {
                gt.isWildcard -> formatWildcard(gt.lowerBound, gt.upperBounds, maxDepth, depth + 1)
                gt.isPlaceholder -> gt.name?.takeIf { it.isNotBlank() } ?: "?"
                else -> gt.type?.formatSimpleTypeAt(maxDepth, depth + 1) ?: gt.name ?: "?"
            }
        }
        "$nameWithoutPackage<$formattedArgs>"
    }
}

private fun formatWildcard(lower: ClassNode?, uppers: Array<ClassNode>?, maxDepth: Int, depth: Int): String = when {
    lower != null -> "? super ${lower.formatSimpleTypeAt(maxDepth, depth)}"
    !uppers.isNullOrEmpty() && uppers.singleOrNull()?.name != "java.lang.Object" ->
        "? extends ${uppers.joinToString(" & ") { it.formatSimpleTypeAt(maxDepth, depth) }}"
    else -> "?"
}

private fun ClassNode.isCompoundType() = isArray || !genericsTypes.isNullOrEmpty()

private fun ClassNode.hasTypePosition(): Boolean {
    val singleLine = lineNumber > 0 && lineNumber == lastLineNumber
    return singleLine && columnNumber > 0 && lastColumnNumber > columnNumber
}
