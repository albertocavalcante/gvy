// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalAssignmentsTest {

    private class CountingAstModel(private val delegate: GroovyAstModel) : GroovyAstModel by delegate {
        var getAllNodesCalls = 0

        override fun getAllNodes(): List<ASTNode> {
            getAllNodesCalls++
            return delegate.getAllNodes()
        }
    }

    @Test
    fun `hasValueBinding indexes assignments once across repeated queries`() {
        val code = """
            def bound = 1
            println bound
            println missing
            scriptVar = 2
            println scriptVar
        """.trimIndent()
        val uri = URI.create("file:///LocalAssignmentsIndex.groovy")
        val parsed = GroovyParserFacade().parse(ParseRequest(uri, code))
        val counting = CountingAstModel(parsed.astModel)
        val assignments = LocalAssignments(counting)

        val reads = parsed.astModel.getNodes(uri)
            .filterIsInstance<VariableExpression>()
            .filter { it.name in setOf("bound", "missing", "scriptVar") }
            .groupBy { it.name }

        val boundRead = reads.getValue("bound").maxBy { it.lineNumber }
        val missingRead = reads.getValue("missing").single()
        val scriptRead = reads.getValue("scriptVar").maxBy { it.lineNumber }

        assertTrue(assignments.hasValueBinding(boundRead))
        assertFalse(assignments.hasValueBinding(missingRead))
        assertTrue(assignments.hasValueBinding(scriptRead))
        assertEquals(1, counting.getAllNodesCalls, "Expected a single AST scan across all hasValueBinding queries")
    }

    @Test
    fun `inferCallReceiver reuses a provided LocalAssignments instance without re-scanning`() {
        val code = """
            class Example {
                void run() {
                    def x = 'hello'
                    x.toUpperCase()
                    x = 42
                    x.toString()
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///InferCallReceiverReuse.groovy")
        val parsed = GroovyParserFacade().parse(
            ParseRequest(uri, code, compilePhase = Phases.CANONICALIZATION),
        )
        val counting = CountingAstModel(parsed.astModel)
        val assignments = LocalAssignments(counting)

        val calls = parsed.astModel.getNodes(uri)
            .filterIsInstance<MethodCallExpression>()
            .filter { it.methodAsString in setOf("toUpperCase", "toString") }
            .sortedBy { it.lineNumber }

        val first = inferCallReceiver(calls[0].objectExpression, calls[0], counting, assignments) {
            SemanticType.Known("java.lang.String")
        }
        val second = inferCallReceiver(calls[1].objectExpression, calls[1], counting, assignments) {
            SemanticType.Known("java.lang.String")
        }

        assertEquals(SemanticType.Known("java.lang.String"), first)
        assertTrue(second is SemanticType.Unknown, "Reassigned dynamic local should resolve to Unknown, got: $second")
        assertEquals(1, counting.getAllNodesCalls, "Reusing LocalAssignments must scan AST only once")
    }
}
