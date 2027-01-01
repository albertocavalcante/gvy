// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import org.assertj.core.api.Assertions.assertThat
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class JenkinsScenarioAssertionsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `echo hover requires both the step name and its documentation`() {
        val fixture = ScenarioAssertionFixture("jenkins-hover.yaml", root, "echoHover")

        fixture.accepts(hover())
        fixture.rejects(null)
        fixture.rejects(hover("Groovy method echo(String message)"))
        fixture.rejects(hover("$ERROR_TITLE\n\nSignal an error."))
        fixture.rejects(hover("$ERROR_TITLE\n\n$ECHO_DOC"))
        fixture.rejects(hover(ECHO_TITLE))
    }

    @Test
    fun `echo documentation must cover the exact call`() {
        val fixture = ScenarioAssertionFixture("jenkins-hover.yaml", root, "echoHover")

        fixture.rejects(hover().apply { range = null })
        fixture.rejects(hover().apply { range.start.character++ })
        fixture.rejects(hover().apply { range.end.character-- })
        fixture.rejects(hover().apply { range = Range(Position(2, 4), Position(2, 8)) })
    }

    @Test
    fun `another completion cannot supply the echo plugin detail`() {
        val fixture = ScenarioAssertionFixture("jenkins-hover.yaml", root, "echoCompletion")
        val plugin = "Jenkins step (workflow-basic-steps)"
        val echo = CompletionItem("echo")
        val other = CompletionItem("error").apply { detail = plugin }

        fixture.rejects(CompletionList(false, listOf(echo, other)))
        echo.detail = plugin
        fixture.accepts(CompletionList(false, listOf(echo)))
    }

    @Test
    fun `missing library hover is followed by a round trip and a clean protocol exit`() {
        val fixture = ScenarioAssertionFixture("jenkins-pipeline.yaml", root, "afterLibraryHover")
        val steps = fixture.definition.scenario.steps
        val requests = steps.filterIsInstance<ScenarioStep.SendRequest>()
        assertThat(requests.map { it.method })
            .containsExactly("textDocument/hover", "textDocument/documentSymbol")
        assertThat(requests.last().saveAs).isEqualTo("afterLibraryHover")
        assertThat(steps.takeLast(2)).containsExactly(ScenarioStep.Shutdown, ScenarioStep.Exit)

        fixture.accepts(emptyList<Any>())
        fixture.rejects(null)
    }

    private fun hover(value: String = "$ECHO_TITLE\n\n$ECHO_DOC") = Hover(
        MarkupContent(MarkupKind.MARKDOWN, value),
        Range(Position(1, 4), Position(1, 8)),
    )

    private companion object {
        const val ECHO_TITLE = "Jenkins Step\n\n```groovy\necho(message: String)\n```"
        const val ERROR_TITLE = "Jenkins Step\n\n```groovy\nerror(message: String)\n```"
        const val ECHO_DOC = "Print a message to the build log."
    }
}
