// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** A variable is offered with the type it was declared with: a primitive is not boxed (#2644). */
class LocalVariableDetailCompletionTest {
    private val compilation = GroovyCompilationService()
    private val resolver = SemanticTypeResolver(compilation.classpathService.getTypeSolver())

    @AfterEach
    fun close() {
        compilation.clearCaches()
    }

    @Test
    fun `a local or parameter is offered with its declared type`(): Unit = runBlocking {
        val upToCaret = """
            class Use<T extends Number> {
                void run(int step, String given, Map<String, Integer> totals, T item) {
                    int before = 1
                    double ratio = 0.5d
                    Integer boxed = 2
                    String text = 'a'
                    List<String> names = []
                    T held = item
                    for (String each in [given]) {
                        try { } catch (IllegalStateException failure) {
                            for (int i = 0; i < step; i++) {
        """.trimIndent() + "\n                    "
        val lines = upToCaret.lines()
        val details = CompletionProvider.getContextualCompletions(
            uri = "file:///demo/Details.groovy",
            line = lines.lastIndex,
            character = lines.last().length,
            compilationService = compilation,
            semanticResolver = resolver,
            content = "$upToCaret\n                }\n            }\n        }\n    }\n}\n",
        ).groupBy({ it.label }, { it.detail })

        val expected = mapOf(
            "step" to "int step",
            "given" to "String given",
            "before" to "int before",
            "ratio" to "double ratio",
            "boxed" to "Integer boxed",
            "text" to "String text",
            "names" to "List<String> names",
            "totals" to "Map<String, Integer> totals",
            "item" to "T item",
            "held" to "T held",
            "each" to "String each",
            "failure" to "IllegalStateException failure",
            "i" to "int i",
        )

        // Each name is offered once: a second item under the same label would hide which detail is shown.
        assertEquals(expected.mapValues { listOf(it.value) }, details.filterKeys { it in expected.keys })
    }
}
