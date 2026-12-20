// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectCallPathTest {
    private val uri = URI.create("file:///DirectCallPath.groovy")
    private val parser = GroovyParserFacade()

    private fun inspect(code: String): Pair<List<DirectCall>?, List<DirectCall>?> {
        val parsed = parser.parse(ParseRequest(uri, code, compilePhase = Phases.CONVERSION))
        val module = assertNotNull(parsed.ast)
        val marker = parsed.astModel.getNodes(uri).filterIsInstance<MethodCallExpression>()
            .single { it.methodAsString == "marker" }
        return parsed.astModel.directBlockCallPath(marker, module) to
            parsed.astModel.directStatementCallPath(marker, module)
    }

    @Test
    fun `direct closure ancestry and statement ancestry preserve argument shape`() {
        val cases = listOf(
            "pipeline { agent { node { marker() } } }",
            "this.pipeline { this.agent { this.node { marker() } } }",
        )
        for (code in cases) {
            val (blocks, statements) = inspect(code)
            assertEquals(listOf("pipeline", "agent", "node"), assertNotNull(blocks).map { it.name }, code)
            assertTrue(blocks.all { it.closureOnly }, code)
            assertEquals(blocks + DirectCall("marker", false), statements, code)
        }

        val (blocks, _) = inspect("pipeline { agent { node('linux') { marker() } } }")
        val node = assertNotNull(blocks).last()
        assertEquals("node", node.name)
        assertFalse(node.closureOnly)
    }

    @Test
    fun `opaque receiver and nested argument or statement boundaries fail closed`() {
        val cases = listOf(
            "pipeline { agent { wrapper.node { marker() } } }",
            "pipeline { agent { wrapper(node { marker() }) } }",
            "pipeline { agent { if (true) { node { marker() } } } }",
            "pipeline { agent { def x = { node { marker() } } } }",
            "pipeline { agent { wrapper(x: { node { marker() } }) } }",
            "class Fake { def run() { pipeline { agent { node { marker() } } } } }",
        )
        for (code in cases) {
            val (blocks, statements) = inspect(code)
            assertNull(blocks, code)
            assertNull(statements, code)
        }
    }

    @Test
    fun `a named intervening closure is retained for its caller to classify`() {
        val (blocks, _) = inspect("pipeline { agent { wrapper { node { marker() } } } }")
        assertEquals(listOf("pipeline", "agent", "wrapper", "node"), assertNotNull(blocks).map { it.name })
    }
}
