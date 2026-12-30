// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.groovyparser.resolution.typesolvers.ReflectionTypeSolver
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CompletionRepairAndUtf16Test {

    @Test
    fun `member completion works after many non-BMP characters on the same line`(): Unit = runTest {
        val emojis = "\uD83D\uDE80".repeat(25)
        val content = "String marker = \"$emojis\"; marker."
        val labels = completeLabels(content, line = 0, character = content.length)

        assertTrue("toUpperCase" in labels, "Expected String.toUpperCase in $labels")
        assertTrue("substring" in labels, "Expected String.substring in $labels")
    }

    @Test
    fun `member completion works after multiline equality and inequality operators`(): Unit = runTest {
        listOf("==", "!=").forEach { operator ->
            val content = """
                class Sample {
                    boolean check(String a, String b) {
                        if (a $operator
                            b.
                        ) {
                            return true
                        }
                        return false
                    }
                }
            """.trimIndent()
            val lineText = content.lines()[3]
            val labels = completeLabels(content, line = 3, character = lineText.length)

            assertTrue(
                "toUpperCase" in labels,
                "Expected String.toUpperCase after multiline '$operator', got $labels",
            )
        }
    }

    @Test
    fun `tokenIndex remains aligned to original content when previous line assignment is repaired`(): Unit = runTest {
        val content = "import spock.lang.Specification\n" +
            "class FooSpec extends Specification {\n" +
            "    def \"feature\"() {\n" +
            "        expect:\n" +
            "        def x =\n" +
            "// val\n" +
            "        where:\n" +
            "        value << [1]\n" +
            "    }\n" +
            "}\n"

        // Cursor at line 5, character 4 (`// v|al`) sits inside the line comment in original content,
        // and character 6 (`// val|`) sits at its exclusive end; neither should leak Spock data variables.
        val midCommentLabels = completeLabels(content, line = 5, character = 4)
        val endCommentLabels = completeLabels(content, line = 5, character = 6)

        assertFalse(
            "value" in midCommentLabels,
            "Spock data variables must stay suppressed inside comment: $midCommentLabels",
        )
        assertFalse(
            "value" in endCommentLabels,
            "Spock data variables must stay suppressed at comment end: $endCommentLabels",
        )
    }

    @Test
    fun `completion right after closing block comment still offers Spock data variables`(): Unit = runTest {
        val content = "import spock.lang.Specification\n" +
            "class FooSpec extends Specification {\n" +
            "    def \"feature\"() {\n" +
            "        expect:\n" +
            "        def x =\n" +
            "/* c */ // trailing\n" +
            "        where:\n" +
            "        value << [1]\n" +
            "    }\n" +
            "}\n"

        // Cursor at character 7 sits right after closing `*/` on a line that also contains `//`.
        val labels = completeLabels(content, line = 5, character = 7)

        assertTrue("value" in labels, "Expected Spock data variable right after closing block comment: $labels")
    }

    private suspend fun completeLabels(content: String, line: Int, character: Int): Set<String> {
        val service = GroovyCompilationService(CompletionRepairAndUtf16Test::class.java.classLoader)
        val uri = URI.create("file:///src/test/groovy/CompletionRepairAndUtf16Sample.groovy")
        return try {
            CompletionProvider.getContextualCompletions(
                uri.toString(),
                line,
                character,
                service,
                SemanticTypeResolver(ReflectionTypeSolver()),
                content,
            ).map { it.label }.toSet()
        } finally {
            service.clearCaches()
        }
    }
}
