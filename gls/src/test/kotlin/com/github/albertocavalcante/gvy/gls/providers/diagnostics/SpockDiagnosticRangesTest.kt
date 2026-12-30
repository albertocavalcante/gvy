// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import com.github.albertocavalcante.gvy.diagnostics.codenarc.CodeNarcDiagnosticProvider
import com.github.albertocavalcante.gvy.gls.services.codeNarcStreamingProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.URI
import java.nio.file.Path
import kotlin.test.assertEquals

class SpockDiagnosticRangesTest {
    @Test
    fun `a whitespace-only row keeps the reported range`(): Unit = assertKeepsReportedRange(
        "TrailingWhitespace",
        1,
        "class Demo {",
        "    ",
        "}",
    )

    @Test
    fun `a Javadoc row keeps the reported range`(): Unit = assertKeepsReportedRange(
        "TrailingWhitespace",
        2,
        "class Demo {",
        "    /**",
        "     * Text.   ",
        "     */",
        "    void run() {}",
        "}",
    )

    @Test
    fun `a row inside a multi-line string keeps the reported range`(): Unit = assertKeepsReportedRange(
        "TrailingWhitespace",
        2,
        "class Demo {",
        "    String text = \'\'\'",
        "inside   ",
        "\'\'\'",
        "}",
    )

    @Test
    fun `a row opening a multi-line string keeps the reported indentation`(): Unit = assertKeepsReportedRange(
        "Indentation",
        2,
        "class Demo {",
        "    String run() {",
        "  \"\"\"first",
        "second\"\"\"",
        "    }",
        "}",
    )

    private fun assertKeepsReportedRange(rule: String, row: Int, vararg lines: String): Unit = runBlocking {
        val source = lines.joinToString("\n", postfix = "\n")
        val uri = URI.create("file:///Demo.groovy")
        val provider = CodeNarcDiagnosticProvider(workspace)
        val reported = provider.analyze(source, uri).filter { it.code.left == rule && it.range.start.line == row }
        assertEquals(1, reported.size, "CodeNarc must report $rule on row $row")

        val shown = codeNarcStreamingProvider(provider).provideDiagnostics(uri, source).toList()
            .filter { it.code.left == rule && it.range.start.line == row }
        assertEquals(reported.map { it.range }, shown.map { it.range })
    }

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
        val adapter = codeNarcStreamingProvider(CodeNarcDiagnosticProvider(workspace))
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
