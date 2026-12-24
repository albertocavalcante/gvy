// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ExcludedSource
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.DiagnosticSeverity
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CompilationDegradationDiagnosticTest {

    private val mapper = CompilationResultMapper()
    private val content = "class A {}"

    private fun parsed(): ParseResult = GroovyParserFacade().parse(
        ParseRequest(uri = URI.create("file:///w/A.groovy"), content = content, compilePhase = Phases.CANONICALIZATION),
    )

    private fun degraded(excluded: List<ExcludedSource> = emptyList()) = parsed().let {
        it.copy(
            outcome = ParseOutcome(
                requestedPhase = Phases.CANONICALIZATION,
                achievedPhase = Phases.CONVERSION,
                excludedSources = excluded,
                fallback = Fallback.COMPILATION_FAILED,
                fallbackReason = "Base.groovy: unable to resolve class com.missing.Base",
            ),
        )
    }

    @Test
    fun `a clean compile gets no degradation diagnostic`() {
        assertTrue(mapper.map(parsed(), content).diagnostics.isEmpty())
    }

    @Test
    fun `a compile that fell back to conversion says types are not resolved`() {
        val diagnostic = mapper.map(degraded(), content).diagnostics.single()

        assertEquals(DEGRADED_DIAGNOSTIC_CODE, diagnostic.code.left)
        assertEquals(DiagnosticSeverity.Information, diagnostic.severity)
        assertEquals(0, diagnostic.range.start.line)
        assertEquals(0, diagnostic.range.start.character)
        assertEquals(
            "Type analysis is limited: compilation could not finish. " +
                "Base.groovy: unable to resolve class com.missing.Base",
            diagnostic.message,
        )
    }

    @Test
    fun `missing dependencies get actionable summaries without compiler phase boilerplate`() {
        val outcome = ParseOutcome(
            requestedPhase = Phases.CANONICALIZATION,
            achievedPhase = Phases.CONVERSION,
            fallback = Fallback.COMPILATION_FAILED,
            fallbackReason = "GroovyRuntimeException: Unable to load class: org.slf4j.Logger",
        )
        assertEquals(
            "Type analysis is limited: compilation could not load org.slf4j.Logger. Check project dependencies.",
            outcome.userMessage(),
        )
        assertTrue(outcome.describe("A.groovy").contains("CONVERSION"))
        assertEquals(
            outcome.userMessage(),
            outcome.copy(fallbackReason = "NoClassDefFoundError: org/slf4j/Logger").userMessage(),
        )
    }

    @Test
    fun `compiler boilerplate is replaced and exclusion context stays bounded`() {
        val outcome = ParseOutcome(
            requestedPhase = Phases.CANONICALIZATION,
            achievedPhase = Phases.CONVERSION,
            fallback = Fallback.COMPILATION_FAILED,
            fallbackReason = "Compilation failed: startup failed:",
            excludedSources = (0..9).map { ExcludedSource("/w/Broken$it.groovy", "broken") },
        )
        val diagnostic = assertNotNull(outcome.toDegradationDiagnostic())
        assertTrue(!diagnostic.message.contains("startup failed"))
        assertTrue(!diagnostic.message.contains("CONVERSION"))
        assertTrue(diagnostic.message.contains("and 7 more"))
        assertTrue(!diagnostic.message.contains("Broken9.groovy"))
    }

    @Test
    fun `excluded sources are named by file in the same diagnostic, also from the cache`() {
        val excluded = listOf(ExcludedSource("/w/src/Broken.groovy", "unable to resolve class com.missing.Base"))

        val diagnostic = assertNotNull(mapper.mapFromCache(degraded(excluded), content)).diagnostics.single()

        assertTrue(
            diagnostic.message.endsWith(
                "Excluded from this compile because they fail to compile: Broken.groovy",
            ),
            diagnostic.message,
        )
    }

    @Test
    fun `excluding a broken file without losing types is not announced to the user`() {
        val excluded = listOf(ExcludedSource("/w/src/Broken.groovy", "boom"))
        val result = parsed().let { it.copy(outcome = it.outcome.copy(excludedSources = excluded)) }

        assertTrue(mapper.map(result, content).diagnostics.isEmpty())
    }

    @Test
    fun `stubbed classes degrade the outcome and are named in the log line but add no diagnostic`() {
        val stubbed = listOf("spock.lang.Specification")
        val result = parsed().let { it.copy(outcome = it.outcome.copy(stubbedClasses = stubbed)) }

        assertTrue(result.outcome.isDegraded)
        assertTrue(result.outcome.describe("A.groovy").contains("spock.lang.Specification"))
        assertTrue(mapper.map(result, content).diagnostics.isEmpty())
    }

    @Test
    fun `a too deeply nested file says analysis was skipped without blaming dependencies`() {
        val deep = "x { ".repeat(500) + "}".repeat(500)
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = URI.create("file:///w/A.groovy"),
                content = deep,
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        val diagnostics = mapper.map(result, deep).diagnostics

        val parserError = diagnostics.single { it.severity == DiagnosticSeverity.Error }
        assertEquals("too-deeply-nested", parserError.code.left)
        assertEquals(
            "Nested deeper than 100 levels; analysis skipped for this file",
            parserError.message,
        )
        val degraded = diagnostics.single { it.code.left == DEGRADED_DIAGNOSTIC_CODE }
        assertEquals("Analysis skipped for this file: nested deeper than 100 levels.", degraded.message)
        assertTrue(diagnostics.none { it.message.contains("dependencies") })
    }
}
