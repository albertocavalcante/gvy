// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import com.github.albertocavalcante.gvy.diagnostics.codenarc.CodeNarcDiagnosticProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.URI
import java.nio.file.Path
import kotlin.test.assertEquals

class SpockDiagnosticRangesTest {
    private val workspace = object : WorkspaceContext {
        override val root: Path? = null
        override fun getConfiguration(): DiagnosticConfiguration = object : DiagnosticConfiguration {
            override val isEnabled = true
            override val propertiesFile: String? = null
            override val autoDetectConfig = false
        }
    }

    @Test
    fun `the editor anchors all eleven findings on visible tokens`(): Unit = runBlocking {
        // spockframework/spock-example 1b75e0e, HelloSpockSpec, with the failing row from the editor.
        val source = """
            import spock.lang.Specification

            class HelloSpockSpec extends Specification {
              def "length of Spock's and his friends' names"() {
                expect:
                name.size() == length

                where:
                name     | length
                "Spock"  | 9
                "Kirk"   | 4
                "Scotty" | 6
              }
            }
        """.trimIndent() + "  "
        val adapter = DiagnosticProviderAdapter(CodeNarcDiagnosticProvider(workspace), "codenarc")
        val uri = URI.create("file:///HelloSpockSpec.groovy")
        val diagnostics = adapter.provideDiagnostics(uri, source).toList()
        val lines = source.lines()
        val rendered = diagnostics.groupBy { it.range.start.line }.toSortedMap().flatMap { (line, group) ->
            listOf(lines[line].trimEnd()) + group.sortedBy { it.code.left }.map {
                val (start, end) = it.range.start to it.range.end
                assertEquals(line, end.line)
                " ".repeat(start.character) + "^".repeat(end.character - start.character) + " " + it.code.left
            }
        }
        assertEquals(
            """
            class HelloSpockSpec extends Specification {
                                                       ^ ClassStartsWithBlankLine
              def "length of Spock's and his friends' names"() {
              ^^^ Indentation
                "Spock"  | 9
                ^^^^^^^ Indentation
                ^^^^^^^ UnnecessaryGString
                "Kirk"   | 4
                ^^^^^^ Indentation
                ^^^^^^ UnnecessaryGString
                "Scotty" | 6
                ^^^^^^^^ Indentation
                ^^^^^^^^ UnnecessaryGString
            }
            ^ ClassEndsWithBlankLine
            ^ FileEndsWithoutNewline
            ^ TrailingWhitespace
            """.trimIndent(),
            rendered.joinToString("\n"),
        )
    }
}
