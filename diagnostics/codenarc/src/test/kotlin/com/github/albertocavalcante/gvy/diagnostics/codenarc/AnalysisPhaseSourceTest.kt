// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codehaus.groovy.control.Phases
import org.codenarc.source.SourceString
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.IOException
import java.net.URI
import java.util.concurrent.CancellationException
import kotlin.test.assertFails
import kotlin.test.assertSame

/** Engine failures and cancellation are not compile failures: they reach the rule that asked for the AST (#1740). */
class AnalysisPhaseSourceTest {
    @TestFactory
    fun `a failing parser propagates its exception from the AST`(): List<DynamicTest> = listOf(
        IOException("boom"),
        CancellationException("cancelled"),
    ).map { failure ->
        dynamicTest(failure.javaClass.simpleName) {
            val source = AnalysisPhaseSource(
                SourceString("class A {}"),
                Phases.SEMANTIC_ANALYSIS,
                URI.create("file:///A.groovy"),
            ) { throw failure }

            source.use { assertSame(failure, assertFails { it.ast }) }
        }
    }
}
