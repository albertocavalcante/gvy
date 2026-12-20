// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native.adapters

import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.TypeContext
import com.github.albertocavalcante.gvy.semantics.native.NativeCalculators
import com.github.albertocavalcante.gvy.semantics.native.NativeTypeContext
import org.codehaus.groovy.ast.MethodNode
import kotlin.reflect.KClass

/**
 * Calculator for MethodNode - resolves to the method's return type.
 */
object MethodNodeCalculator : TypeCalculator<MethodNode> {
    override val nodeType: KClass<MethodNode> = MethodNode::class
    override val priority: Int = NativeCalculators.NATIVE_ADAPTER_PRIORITY

    override fun calculate(node: MethodNode, context: TypeContext): SemanticType? =
        NativeTypeContext.fromClassNode(node.returnType)
}
