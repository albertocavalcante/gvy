// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class GroovySourceMemberMatcherTest {

    @Test
    fun `finds opts and after following unbalanced slashy and dollar-slashy braces`() {
        val cases = listOf(
            "slashy-open" to "def a = s =~ /\\{(\\w+)/",
            "dollar-slashy-open" to "def a = \$/\\{(\\w+)/\$",
        )
        for ((label, regexLine) in cases) {
            val groovy = """
                package com.example

                class PatternHolder {
                    def regexes(String s) {
                        $regexLine
                        a
                    }

                    /** Options method with list, map, and closure defaults. */
                    void opts(String a, List b = [1, 2], Map m = [k: 1, v: 2], Closure fn = { x, y -> x }) {}

                    /** Method after unbalanced slashy string and opts. */
                    void after() {}
                }
            """.trimIndent()

            val optsMatch = assertNotNull(
                findGroovyMethodMatchInContent(
                    content = groovy,
                    className = "com.example.PatternHolder",
                    methodName = "opts",
                    parameterCount = 4,
                    parameterTypes = listOf(
                        "java.lang.String",
                        "java.util.List",
                        "java.util.Map",
                        "groovy.lang.Closure",
                    ),
                ),
                label,
            )
            assertEquals(10, optsMatch.lineNumber, label)

            val afterMatch = assertNotNull(
                findGroovyMethodMatchInContent(
                    content = groovy,
                    className = "com.example.PatternHolder",
                    methodName = "after",
                    parameterCount = 0,
                    parameterTypes = emptyList(),
                ),
                label,
            )
            assertEquals(13, afterMatch.lineNumber, label)
        }
    }

    @Test
    fun `excludes GString interpolations and propagates mid-lex cancellation`() {
        val groovy = """
            package com.example

            class Greeting {
                String label = "${'$'}first ${'$'}last"
                String last = "Doe"
            }
        """.trimIndent()
        val lastField = assertNotNull(findGroovyFieldMatchInContent(groovy, "com.example.Greeting", "last"))
        assertEquals(5, lastField.lineNumber)

        val largeGroovy = "package com.example\nclass Big {\n" + "    int x = 1 + 2\n".repeat(300) + "}\n"
        val checks = AtomicInteger(0)
        assertFailsWith<CancellationException> {
            findGroovyMethodMatchInContent(largeGroovy, "com.example.Big", "missing", 0, emptyList()) {
                if (checks.incrementAndGet() >= 4) throw CancellationException("cancelled during lexing")
            }
        }
        assertEquals(4, checks.get())
    }

    @Test
    fun `handles angle operators, generic defaults, and parameterized param annotations`() {
        val groovy = """
            package com.example

            class EdgeParams {
                void compare(boolean ok = a < b, String name) {}
                void shift(int mask = 1 << 4, String name) {}
                void spaceship(int cmp = a <=> b, String name) {}
                void configure(Map opts = new HashMap<String, Integer>(), String name) {}
                void configureSpaced(Map opts = new HashMap <String, Integer>(), String name) {}
                void accept(Map<String, @Nullable Object> values, int count) {}
                void marked(Map<@Mark(value = "x") ?, String> values, int count) {}
                void annotated(@RequestParam(value = "id") String id) {}
            }
        """.trimIndent()

        fun assertMethodLine(methodName: String, parameterTypes: List<String>, expectedLine: Int) {
            val match = assertNotNull(
                findGroovyMethodMatchInContent(
                    groovy,
                    "com.example.EdgeParams",
                    methodName,
                    parameterTypes.size,
                    parameterTypes,
                ),
            )
            assertEquals(expectedLine, match.lineNumber)
        }

        assertMethodLine("compare", listOf("boolean", "java.lang.String"), 4)
        assertMethodLine("shift", listOf("int", "java.lang.String"), 5)
        assertMethodLine("spaceship", listOf("int", "java.lang.String"), 6)
        assertMethodLine("configure", listOf("java.util.Map", "java.lang.String"), 7)
        assertMethodLine("configureSpaced", listOf("java.util.Map", "java.lang.String"), 8)
        assertMethodLine("accept", listOf("java.util.Map", "int"), 9)
        assertMethodLine("marked", listOf("java.util.Map", "int"), 10)
        assertMethodLine("annotated", listOf("java.lang.String"), 11)
    }
}
