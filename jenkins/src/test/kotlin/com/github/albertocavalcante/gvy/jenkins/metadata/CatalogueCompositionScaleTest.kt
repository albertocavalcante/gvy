// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.metadata

import com.github.albertocavalcante.gvy.gdsl.model.GdslParseResult
import com.github.albertocavalcante.gvy.gdsl.model.MethodDescriptor
import com.github.albertocavalcante.gvy.jenkins.gdsl.JenkinsGdslAdapter
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/** Composing a controller-sized GDSL stays near linear: no per-entry list copy or repeated fingerprint. */
class CatalogueCompositionScaleTest {
    private val adapter = JenkinsGdslAdapter()

    private fun source(namespace: String): List<TypedSymbol> {
        // 2,000 declarations, every name declared twice, as a controller GDSL does.
        val methods = (0 until METHODS).map { index -> MethodDescriptor("step${index / 2}", "void") }
        val converted = adapter.convert(GdslParseResult(methods, emptyList()), sourceNamespace = namespace)
        return assertNotNull(converted.typedCatalogue).symbols
    }

    @Test
    fun `two controller-sized GDSL sources compose and project quickly`() {
        val first = source("first")
        val second = source("second")

        val timed = measureTimedValue {
            val composed = TypedCatalogue().withLegacyContributions(first).withLegacyContributions(second)
            composed to composed.projectSteps(SymbolKind.EXECUTABLE_STEP)
        }
        val (catalogue, steps) = timed.value

        assertEquals(2 * METHODS, catalogue.symbols.size)
        assertEquals(METHODS / 2, steps.size)
        assertTrue(timed.duration < BUDGET_SECONDS.seconds, "composition took ${timed.duration}")
    }

    private companion object {
        const val METHODS = 2_000

        // Generous for shared CI runners; the earlier quadratic composition took far longer.
        const val BUDGET_SECONDS = 5L
    }
}
