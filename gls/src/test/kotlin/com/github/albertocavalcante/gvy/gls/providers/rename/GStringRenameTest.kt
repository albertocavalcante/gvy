// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Renaming symbols interpolated directly beside another `$` in GStrings (#3136).
 * `<x>` marks each expected edit; the first mark is where rename starts.
 */
class GStringRenameTest {
    @TempDir
    lateinit var workspace: Path

    private val rename by lazy { SingleFileRename(workspace) }

    @Test
    fun `property interpolated before another shorthand name is renamed`(): Unit = assertRenamed(
        """
        class C {
            String <name>
            def f() { [1].collect { "${'$'}<name>${'$'}it" } }
        }
        """,
    )

    @Test
    fun `property interpolated before a braced expression is renamed`(): Unit = assertRenamed(
        """
        class C {
            String <name>
            def f() { [1].collect { "${'$'}<name>${'$'}{it}" } }
        }
        """,
    )

    @Test
    fun `property interpolated after another shorthand name is renamed`(): Unit = assertRenamed(
        """
        class C {
            String <name>
            def f() { [1].collect { "${'$'}it${'$'}<name>" } }
        }
        """,
    )

    @Test
    fun `property path interpolated before another shorthand name is renamed`(): Unit = assertRenamed(
        """
        class C {
            String <n>
        }
        String f(C c, String x) { "${'$'}c.<n>${'$'}x" }
        """,
    )

    @Test
    fun `local variable interpolated before another dollar is renamed across string forms`(): Unit = assertRenamed(
        """
        class G {
            def run(String b) {
                def <a> = 'x'
                return [
                    "${'$'}<a>${'$'}b",
                    ""${'"'}${'$'}<a>${'$'}b""${'"'},
                    /${'$'}<a>${'$'}b/,
                ]
            }
        }
        """,
    )

    @Test
    fun `parameter interpolated before another shorthand name is renamed`(): Unit = assertRenamed(
        """
        class G {
            String run(String <a>, String b) {
                return "${'$'}<a>${'$'}b"
            }
        }
        """,
    )

    @Test
    fun `local variable repeated in adjacent interpolations renames both occurrences`(): Unit = assertRenamed(
        """
        class G {
            String run() {
                def <a> = 'x'
                return "${'$'}<a>${'$'}<a>"
            }
        }
        """,
    )

    @Test
    fun `renaming a variable leaves a distinct dollar-containing identifier untouched`(): Unit = assertRenamed(
        """
        class G {
            String run(String b) {
                def <a> = 'x'
                def a${'$'}b = 'keep'
                return "${'$'}<a>${'$'}b" + a${'$'}b
            }
        }
        """,
    )

    private fun assertRenamed(marked: String) {
        val fixture = Marked(marked.trimIndent())
        val renamed = runBlocking { rename.apply(fixture.source, fixture.start, "renamed") }.getOrThrow()
        assertEquals(fixture.expected, renamed)
        val prepared = runBlocking { rename.prepare(fixture.source, fixture.start) }.getOrThrow()
        assertEquals(fixture.name, prepared?.placeholder)
    }

    private class Marked(marked: String) {
        val name = checkNotNull(MARK.find(marked)).groupValues[1]
        val source = marked.replace("<$name>", name)
        val expected = marked.replace("<$name>", "renamed")
        val start: Position = marked.substringBefore("<$name>")
            .let { before ->
                Position(before.count { it == '\n' }, before.length - (before.lastIndexOf('\n') + 1))
            }
    }

    private companion object {
        val MARK = Regex("<([a-zA-Z]+)>")
    }
}
