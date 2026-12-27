// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.converters

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class LocationConverterTest {

    private lateinit var compilationService: GroovyCompilationService

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
    }

    @Test
    fun `test nodeToLocation with valid AST node`(): Unit = runTest {
        // Arrange
        val content = """
            def variable = "test"
            println variable
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        val visitor = assertNotNull(compilationService.getAstModel(uri), "Should have AST model after compilation")

        // Find a node in the AST
        val targetNode = assertNotNull(
            visitor.getNodeAt(uri, com.github.albertocavalcante.groovyparser.ast.types.Position(1, 8))
                ?: visitor.getAllNodes().find { it.lineNumber > 0 && it.columnNumber > 0 },
            "Should find node with valid position",
        )

        // Act
        val location = assertNotNull(targetNode.toLspLocation(visitor), "Expected location for positioned node")

        assertEquals(uri.toString(), location.uri, "Location URI should match")
        assertTrue(location.range.start.line >= 0, "Start line should be non-negative")
        assertTrue(location.range.start.character >= 0, "Start character should be non-negative")
        assertTrue(location.range.end.line >= location.range.start.line, "End line should be >= start line")
    }

    @Test
    fun `test nodeToLocation with node without position`(): Unit = runTest {
        val content = """
            def variable = "test"
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        val visitor = assertNotNull(compilationService.getAstModel(uri), "Should have AST model")
        val unpositionedNode = ConstantExpression("unpositioned")

        assertNull(
            unpositionedNode.toLspLocation(visitor),
            "Should return null for an AST node without source position",
        )
    }

    @Test
    fun `test nodeToRange`(): Unit = runTest {
        // Arrange
        val content = """
            def variable = "test"
        """.trimIndent()

        val uri = URI.create("file:///test.groovy")

        // Compile the content
        val result = compilationService.compile(uri, content)
        assertTrue(result.isSuccess, "Compilation should succeed")

        val visitor = assertNotNull(compilationService.getAstModel(uri), "Should have AST model")

        val allNodes = visitor.getAllNodes()
        val nodeWithPosition = assertNotNull(
            allNodes.find { it.lineNumber > 0 && it.columnNumber > 0 },
            "Should find node with valid position",
        )

        // Act
        val range = nodeWithPosition.toLspRange()

        // Assert - For nodes with valid positions, we should get a range
        range?.let {
            assertTrue(it.start.line >= 0, "Start line should be non-negative")
            assertTrue(it.start.character >= 0, "Start character should be non-negative")
            assertTrue(it.end.line >= it.start.line, "End line should be >= start line")

            // For single-token nodes, end position should be after start position
            if (it.end.line == it.start.line) {
                assertTrue(
                    it.end.character >= it.start.character,
                    "End character should be >= start character on same line",
                )
            }
        } ?: fail("Expected range for node with valid position but got null")
    }
}
