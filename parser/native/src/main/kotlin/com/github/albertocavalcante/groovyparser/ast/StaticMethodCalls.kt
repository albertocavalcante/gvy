// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression

/** True when this node is a compiler-rewritten [StaticMethodCallExpression]. */
fun ASTNode.isStaticMethodCall(): Boolean = this is StaticMethodCallExpression

/** Returns the called method name when this node is a [StaticMethodCallExpression], or null otherwise. */
fun ASTNode.staticMethodCallName(): String? = (this as? StaticMethodCallExpression)?.method?.takeIf { it.isNotEmpty() }
