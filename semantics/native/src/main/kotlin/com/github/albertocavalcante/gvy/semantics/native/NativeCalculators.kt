// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculatorRegistry
import com.github.albertocavalcante.gvy.semantics.calculator.impl.BinaryExpressionCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.impl.ConstantExpressionCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.impl.ConstructorCallExpressionCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.impl.GStringExpressionCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.impl.ListExpressionCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.impl.MapExpressionCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.impl.MethodCallCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.impl.PropertyAccessCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.CastExpressionCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.ClosureExpressionAdapter
import com.github.albertocavalcante.gvy.semantics.native.adapters.DeclarationExpressionAdapter
import com.github.albertocavalcante.gvy.semantics.native.adapters.FieldNodeCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.MethodNodeCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.ParameterCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.TernaryExpressionAdapter
import com.github.albertocavalcante.gvy.semantics.native.adapters.VariableExpressionAdapter

/**
 * Factory for creating a registry with native Groovy AST support.
 *
 * Extends DefaultCalculators (reflection-based) with scope-aware calculators
 * that require native AST access.
 */
object NativeCalculators {

    internal const val NATIVE_ADAPTER_PRIORITY = 20
    const val SCOPE_AWARE_PRIORITY = NATIVE_ADAPTER_PRIORITY

    /**
     * Create a registry with all calculators for native Groovy AST.
     *
     * Priority order:
     * 1. Direct-node and scope-aware native adapters (priority 20)
     * 2. Reflection-based default calculators (priority 0)
     */
    fun createRegistry(): TypeCalculatorRegistry = TypeCalculatorRegistry.builder()
        // Direct node type calculators (high priority)
        .register(FieldNodeCalculator)
        .register(MethodNodeCalculator)
        .register(ParameterCalculator)
        // Scope-aware calculators (high priority)
        .register(VariableExpressionAdapter)
        .register(DeclarationExpressionAdapter)
        .register(ClosureExpressionAdapter)
        .register(CastExpressionCalculator)
        .register(TernaryExpressionAdapter)
        // Reflection-based calculators from Phase 2
        .register(ConstantExpressionCalculator())
        .register(GStringExpressionCalculator())
        .register(ConstructorCallExpressionCalculator())
        .register(BinaryExpressionCalculator())
        .register(ListExpressionCalculator())
        .register(MapExpressionCalculator())
        .register(MethodCallCalculator())
        .register(PropertyAccessCalculator())
        .build()
}
