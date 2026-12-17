// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeoutException
import kotlin.io.path.readText
import kotlin.io.path.writeText

class DiagnosticScenarioAssertionsTest {
    @TempDir
    lateinit var root: Path

    private val uri get() = root.resolve("src/Problem.groovy").toUri().toString()

    @Test
    fun `a saved diagnostic is checked against the syntax scenario`() {
        val fixture = ScenarioAssertionFixture("diagnostics-syntax.yaml", root, "initialDiagnostics")
        fixture.accepts(publication(line = 0))
    }

    @Test
    fun `the wrong line fails the range assertion`() {
        val fixture = ScenarioAssertionFixture("diagnostics-syntax.yaml", root, "initialDiagnostics")
        assertThatThrownBy { fixture.accepts(publication(line = 1)) }
            .isInstanceOf(AssertionError::class.java)
            .hasMessageContaining("$.diagnostics[0].range.start.line")
    }

    @Test
    fun `the wait skips another version and checks the selected publication`() {
        val fixture = ScenarioAssertionFixture("diagnostics-syntax.yaml", root, "initialDiagnostics")
        fixture.replayNotification {
            publishDiagnostics(publication(line = 1).apply { version = 2 })
            publishDiagnostics(publication(line = 0))
        }
    }

    @Test
    fun `a publication for another document cannot satisfy the wait`() {
        val fixture = ScenarioAssertionFixture("diagnostics-syntax.yaml", root, "initialDiagnostics")
        assertThatThrownBy {
            fixture.replayNotification {
                publishDiagnostics(publication(line = 0).apply { uri = "file:///Other.groovy" })
            }
        }.isInstanceOf(TimeoutException::class.java)
            .hasMessageContaining("textDocument/publishDiagnostics")
    }

    @Test
    fun `a selected publication must still pass its separate assertion`() {
        val fixture = ScenarioAssertionFixture("diagnostics-syntax.yaml", root, "initialDiagnostics")
        assertThatThrownBy {
            fixture.replayNotification { publishDiagnostics(publication(line = 1)) }
        }.isInstanceOf(AssertionError::class.java)
            .hasMessageContaining("$.diagnostics[0].range.start.line")
    }

    @Test
    fun `a queued second candidate cannot leak into the next replay`() {
        val fixture = ScenarioAssertionFixture("diagnostics-syntax.yaml", root, "initialDiagnostics")
        fixture.replayNotification {
            publishDiagnostics(publication(line = 0))
            publishDiagnostics(publication(line = 0))
        }

        assertThatThrownBy { fixture.replayNotification {} }
            .isInstanceOf(TimeoutException::class.java)
    }

    @Test
    fun `a misspelled wait field fails when loading the fixture`() {
        val source = Path.of(resolveScenarioDir()).resolve("diagnostics-syntax.yaml")
        val typo = root.resolve("typo.yaml")
        typo.writeText(source.readText().replace("saveAs:", "saveAas:"))

        assertThatThrownBy { ScenarioAssertionFixture(typo.toString(), root, "initialDiagnostics") }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("typo.yaml")
            .hasCauseInstanceOf(ScenarioParseException::class.java)
    }

    @Test
    fun `a wait without a later assertion selects the cleared publication`() {
        val fixture = ScenarioAssertionFixture("diagnostics-syntax.yaml", root, "postChangeDiagnostics")
        val cleared = fixture.replayWait {
            publishDiagnostics(publication(line = 0).apply { version = 2 })
            publishDiagnostics(PublishDiagnosticsParams(uri, emptyList(), 2))
        }

        assertThat(cleared.jsonObject.getValue("version")).isEqualTo(JsonPrimitive(2))
        assertThat(cleared.jsonObject.getValue("diagnostics").jsonArray).isEmpty()
    }

    @Test
    fun `asking for a separate assertion on a wait-only result fails before delivery`() {
        val fixture = ScenarioAssertionFixture("diagnostics-syntax.yaml", root, "postChangeDiagnostics")

        assertThatThrownBy { fixture.replayNotification { error("unexpected delivery") } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Expected one assertion for 'postChangeDiagnostics'")
    }

    private fun publication(line: Int): PublishDiagnosticsParams {
        val diagnostic = Diagnostic().apply {
            range = Range(Position(line, 0), Position(line, 1))
            message = "Unclosed '{': expected '}' before end of file."
            severity = DiagnosticSeverity.Error
        }
        return PublishDiagnosticsParams(uri, listOf(diagnostic), 1)
    }
}
