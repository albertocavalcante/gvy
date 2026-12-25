// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.ast.NodeRelationshipTracker
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.visitor.RecursiveAstVisitor
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.control.CompilationFailedException
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals

class MissingClassStubsOverflowTest {
    private val request = ParseRequest(
        uri = URI.create("file:///w/Uses.groovy"),
        content = "class Uses { MissingType field }",
        compilePhase = Phases.CANONICALIZATION,
    )

    /** A compile that reports an unresolved class, as a stub round would learn from, and then ran out of stack. */
    private fun overflowedWithUnresolvedClass(): ParseResult {
        val unit = CompilationUnit()
        val config = CompilerConfiguration()
        unit.addSource(
            SourceUnit(request.sourceUnitName, request.content, config, unit.classLoader, unit.errorCollector),
        )
        try {
            unit.compile(request.compilePhase)
        } catch (_: CompilationFailedException) {
            // the unresolved class is in the error collector: that is what the stub rounds read
        }
        val astModel = RecursiveAstVisitor(NodeRelationshipTracker())
        return ParseResult(
            ast = null,
            compilationUnit = unit,
            sourceUnit = unit.iterator().next(),
            diagnostics = emptyList(),
            symbolTable = SymbolTable(),
            astModel = astModel,
            outcome = overflowOutcome(request),
        )
    }

    @Test
    fun `an overflow is not recompiled with stubs`() {
        var compiles = 0

        val result = MissingClassStubs.compile(request) { _, _ ->
            compiles++
            overflowedWithUnresolvedClass()
        }

        assertEquals(1, compiles, "the same text overflows again; stubs would only cost another compile")
        assertEquals(Fallback.STACK_OVERFLOW, result.outcome.fallback)
    }

    @Test
    fun `an overflow of the stub round does not gain the earlier errors`() {
        var compiles = 0
        val overflow = stackOverflowDiagnostic()

        val result = MissingClassStubs.compile(request) { _, _ ->
            val unresolved = overflowedWithUnresolvedClass()
            if (++compiles == 1) {
                unresolved.copy(outcome = ParseOutcome(requestedPhase = request.compilePhase))
            } else {
                unresolved.copy(diagnostics = listOf(overflow))
            }
        }

        assertEquals(2, compiles)
        assertEquals(listOf(overflow), result.diagnostics)
    }

    @Test
    fun `without an overflow the unresolved class is still stubbed and recompiled`() {
        var compiles = 0

        MissingClassStubs.compile(request) { _, _ ->
            compiles++
            overflowedWithUnresolvedClass().let {
                it.copy(outcome = ParseOutcome(requestedPhase = request.compilePhase))
            }
        }

        assertEquals(2, compiles, "control: the stub round runs when nothing overflowed")
    }
}
