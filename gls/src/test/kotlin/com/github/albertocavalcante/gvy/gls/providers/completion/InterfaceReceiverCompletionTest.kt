// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertTrue

/** A receiver declared as an interface from another file completes with that interface's members (#2646). */
class InterfaceReceiverCompletionTest {
    private val compilation = GroovyCompilationService()
    private val resolver = SemanticTypeResolver(compilation.classpathService.getTypeSolver())
    private val shapes = """
        package demo
        interface Named { String label() }
        interface Shape extends Named { double area() }
        class Sq implements Shape {
            double side
            double area() { side * side }
            String label() { 'sq' }
        }
    """.trimIndent()

    @AfterEach
    fun close() {
        compilation.clearCaches()
    }

    @Test
    fun `an interface-typed local offers the interface's own and inherited methods`(): Unit = runBlocking {
        val labels = membersAfter("Shape sh = new Sq(side: 2)\n        sh.")

        assertTrue(labels.containsAll(listOf("area", "label", "toString")), "found $labels")
    }

    @Test
    fun `an interface-typed parameter offers the interface's methods`(): Unit = runBlocking {
        val labels = membersAfter("Shape sh = given\n        sh.")

        assertTrue(labels.containsAll(listOf("area", "label")), "found $labels")
    }

    @Test
    fun `a class-typed local initialised with named arguments offers the class's members`(): Unit = runBlocking {
        val labels = membersAfter("Sq sq = new Sq(side: 2)\n        sq.")

        assertTrue(labels.containsAll(listOf("area", "side")), "found $labels")
    }

    private suspend fun membersAfter(body: String): List<String> {
        assertTrue(compilation.compile(URI.create("file:///demo/Shapes.groovy"), shapes).isSuccess)
        val upToCaret = "package demo\nclass Use {\n    void run(Shape given) {\n        $body"
        val caretLine = upToCaret.lines()
        return CompletionProvider.getContextualCompletions(
            uri = "file:///demo/Use.groovy",
            line = caretLine.lastIndex,
            character = caretLine.last().length,
            compilationService = compilation,
            semanticResolver = resolver,
            content = "$upToCaret\n    }\n}\n",
        ).map { it.label }
    }
}
