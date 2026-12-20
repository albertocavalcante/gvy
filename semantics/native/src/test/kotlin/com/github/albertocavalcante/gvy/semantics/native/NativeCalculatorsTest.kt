// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.CastExpressionCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.ClosureExpressionAdapter
import com.github.albertocavalcante.gvy.semantics.native.adapters.DeclarationExpressionAdapter
import com.github.albertocavalcante.gvy.semantics.native.adapters.FieldNodeCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.MethodNodeCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.ParameterCalculator
import com.github.albertocavalcante.gvy.semantics.native.adapters.TernaryExpressionAdapter
import com.github.albertocavalcante.gvy.semantics.native.adapters.VariableExpressionAdapter
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class NativeCalculatorsTest {
    @Test
    fun `direct and scope aware adapters retain the high priority tier`() {
        val adapters = listOf<TypeCalculator<*>>(
            FieldNodeCalculator,
            MethodNodeCalculator,
            ParameterCalculator,
            VariableExpressionAdapter,
            DeclarationExpressionAdapter,
            ClosureExpressionAdapter,
            CastExpressionCalculator,
            TernaryExpressionAdapter,
        )

        assertEquals(20, NativeCalculators.SCOPE_AWARE_PRIORITY)
        for (adapter in adapters) {
            assertEquals(20, adapter.priority, "${adapter.nodeType.simpleName} priority")
        }
    }
}
