// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import org.codehaus.groovy.control.Phases
import org.codenarc.source.SourceString
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.IOException
import java.net.URI
import java.util.concurrent.CancellationException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Engine failures and cancellation are not compile failures: they reach the rule that asked for the AST (#1740). */
class AnalysisPhaseSourceTest {
    @Test
    fun `a missing import skips the rule without a separate syntax parse`() {
        var parses = 0
        val source = AnalysisPhaseSource(
            SourceString("import absent.LibraryType\nclass A { LibraryType value }"),
            Phases.SEMANTIC_ANALYSIS,
            URI.create("file:///A.groovy"),
        ) {
            parses++
            GroovyParserFacade()
        }

        source.use {
            it.beginRule("NeedsTypes")
            assertNull(it.ast)
            val failure = assertNotNull(it.skipped())
            assertEquals(listOf("NeedsTypes"), failure.rules)
            assertContains(failure.reason, "absent.LibraryType")
            assertEquals(1, parses)
        }
    }

    @Test
    fun `a broken buffer does not receive a skipped rule hint`() {
        AnalysisPhaseSource(
            SourceString("class A {"),
            Phases.SEMANTIC_ANALYSIS,
            URI.create("file:///A.groovy"),
        ).use {
            it.beginRule("NeedsTypes")
            assertNull(it.ast)
            assertNull(it.skipped())
        }
    }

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
