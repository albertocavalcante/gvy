// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.testing.client.HarnessLanguageClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.services.TextDocumentService
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class FormattingScenarioAssertionsTest {
    private val definition by lazy { loadScenario("formatting-basic.yaml") }
    private val closure by lazy { loadScenario("formatting-closure-spacing.yaml") }
    private val events = mutableListOf<String>()

    private fun loadScenario(name: String) = ScenarioLoader().load(Path.of(resolveScenarioDir()).resolve(name))

    @Test
    fun `a correct closure stays unchanged through two formatting requests`() {
        val outcome = replay(emptyList<TextEdit>(), emptyList<TextEdit>(), input = closure, firstStatus = NO_OP)
        assertThat(outcome.isSuccessful).describedAs(outcome.completion.toString()).isTrue()
        assertThat(outcome.observed.map { it.id })
            .containsExactly("closure.edits", "closure.noOp", "closure.stable", "closure.stillNoOp")
        assertThat(events).containsExactly("open 1 $CLOSURE", "format", "format")
    }

    @Test
    fun `the actual full document replacement from issue 393 must fail`() {
        val damage = "def doubled = [1, 2, 3].collect {a ->\n    a * 2\n}\n"
        val outcome = replay(listOf(replace(damage)), input = closure)
        assertFailed(outcome, "closure.edits")
        assertThat(events).containsExactly("open 1 $CLOSURE", "format")
    }

    @Test
    fun `null and unrelated closure edits both fail`() {
        assertFailed(replay(null, input = closure), "closure.edits")
        assertFailed(replay(listOf(edit(0, 0, "// unrelated")), input = closure), "closure.edits")
    }

    @Test
    fun `a single deleted space and overlapping edits both fail for a tidy closure`() {
        val space = CLOSURE.indexOf("{ ") + 1
        val deletion = edit(space, space + 1, "")
        assertFailed(replay(listOf(deletion), input = closure), "closure.edits")
        assertFailed(replay(listOf(deletion, replace(CLOSURE)), input = closure), "closure.edits")
    }

    @Test
    fun `an identical closure replacement is still churn`() {
        val outcome = replay(emptyList<TextEdit>(), listOf(replace(CLOSURE)), input = closure, firstStatus = NO_OP)
        assertFailed(outcome, "closure.stable")
    }

    @ParameterizedTest
    @ValueSource(ints = [ERROR, REFUSED, NOT_FOUND, SUCCESS])
    fun `empty closure edits require a real no-op on each pass`(status: Int) {
        assertFailed(replay(emptyList<TextEdit>(), input = closure, firstStatus = status), "closure.noOp")
        val outcome = replay(
            emptyList<TextEdit>(),
            emptyList<TextEdit>(),
            input = closure,
            firstStatus = NO_OP,
            secondStatus = status,
        )
        assertFailed(outcome, "closure.stillNoOp")
    }

    @Test
    fun `apply edits to the opened source and format the updated version again`() {
        val outcome = replay(listOf(replace(FORMATTED)), emptyList<TextEdit>())

        assertThat(outcome.isSuccessful).describedAs(outcome.completion.toString()).isTrue()
        assertThat(outcome.observed.map { it.id }).containsExactlyElementsOf(CHECKS)
        assertThat(events).containsExactly("open 1 $SOURCE", "format", "change 2 $FORMATTED", "format")
    }

    @Test
    fun `a nonempty unrelated edit fails before it reaches the server`() {
        val outcome = replay(listOf(TextEdit(Range(Position(0, 0), Position(0, 0)), "// oops")))

        assertFailed(outcome, "format.text")
        assertThat(outcome.blocked).containsExactly("format.success", "format.stable", "format.noOp")
        assertThat(events).containsExactly("open 1 $SOURCE", "format")
    }

    @ParameterizedTest
    @ValueSource(ints = [ERROR, REFUSED, NOT_FOUND, SUCCESS])
    fun `an empty second reply must be a real no-op`(status: Int) {
        val outcome = replay(listOf(replace(FORMATTED)), emptyList<TextEdit>(), secondStatus = status)

        assertFailed(outcome, "format.noOp")
    }

    @Test
    fun `the first change must come from a successful formatting operation`() {
        val outcome = replay(listOf(replace(FORMATTED)), firstStatus = ERROR)

        assertFailed(outcome, "format.success")
        assertThat(outcome.blocked).containsExactly("format.stable", "format.noOp")
    }

    @Test
    fun `an identical replacement is still churn on the second pass`() {
        val churn = TextEdit(Range(Position(0, 0), Position(5, 0)), FORMATTED)
        assertFailed(replay(listOf(replace(FORMATTED)), listOf(churn)), "format.stable")
    }

    @Test
    fun `a null second response is not an empty list`() {
        assertFailed(replay(listOf(replace(FORMATTED)), null), "format.stable")
    }

    @Test
    fun `out of order edits are simultaneous and keep the original final newline`() {
        val edits = listOf(
            edit(41, 43, "\n    }\n}"),
            edit(16, 17, " {\n    "),
            edit(26, 27, " {\n        "),
        )
        val outcome = replay(edits, emptyList<TextEdit>())

        assertThat(outcome.isSuccessful).describedAs(outcome.completion.toString()).isTrue()
        assertThat(events).containsExactly("open 1 $SOURCE", "format", "change 2 $FORMATTED", "format")
    }

    @Test
    fun `removing only the final newline is a text mismatch`() {
        assertFailed(replay(listOf(replace(FORMATTED.trimEnd()))), "format.text")
        assertThat(events).containsExactly("open 1 $SOURCE", "format")
    }

    @Test
    fun `overlapping edits fail before any checks or partial change`() {
        val outcome = replay(listOf(replace(FORMATTED), edit(2, 3, "A")))

        assertThat((outcome.completion as ScenarioCompletion.Failed).detail).contains("ranges overlap")
        assertThat(outcome.blocked).containsExactlyElementsOf(CHECKS)
        assertThat(events).containsExactly("open 1 $SOURCE", "format")
    }

    @Test
    fun `a missing edit list cannot be applied`() {
        val outcome = replay(null)

        assertThat(
            (outcome.completion as ScenarioCompletion.Failed).detail,
        ).contains("Expected a list of formatting edits")
        assertThat(events).containsExactly("open 1 $SOURCE", "format")
    }

    @Test
    fun `only a YAML boolean can opt into changing a document`() {
        val parser = JacksonScenarioParser()
        for (value in listOf("null", "1", "\"true\"")) {
            val yaml = """
                name: invalid-option
                steps:
                  - formatting:
                      path: Source.groovy
                      applyEdits: $value
            """.trimIndent()
            assertThatThrownBy { parser.parseScenarioDefinition(yaml) }
                .isInstanceOf(ScenarioParseException::class.java)
                .hasRootCauseMessage("formatting.applyEdits must be a boolean")
        }
    }

    @Test
    fun `apply mode rejects a stale opening snapshot before starting a session`() {
        val stale = scenario {
            openDocument("Source.groovy", SOURCE)
            changeDocument("Source.groovy", FORMATTED)
            formatting("Source.groovy", applyEdits = true)
        }

        assertThatThrownBy { ScenarioExecutor(mockk()).execute(stale) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("immediately follow openDocument")
    }

    @Test
    fun `apply mode refuses another document before requesting edits`() {
        val other = scenario {
            openDocument("Source.groovy", SOURCE)
            formatting("Other.groovy", applyEdits = true)
        }
        val outcome = replay(input = other)

        assertThat(
            (outcome.completion as ScenarioCompletion.Failed).detail,
        ).contains("must target the document just opened")
        assertThat(events).containsExactly("open 1 $SOURCE")
    }

    @Test
    fun `the original positional DSL checks the raw response without changing the document`() {
        val input = scenario {
            openDocument("Source.groovy", SOURCE)
            formatting("Source.groovy", 4, true, { jsonPath("$") { notEmpty() } })
        }
        val outcome = replay(listOf(replace(FORMATTED)), input = input)

        assertThat(outcome.isSuccessful).describedAs(outcome.completion.toString()).isTrue()
        assertThat(events).containsExactly("open 1 $SOURCE", "format")
    }

    @Test
    fun `empty edits preserve the marker stripped buffer without sending a change`() {
        val input = scenario {
            openDocument("Source.groovy", "|^cursor|$SOURCE")
            formatting("Source.groovy", applyEdits = true) {
                jsonPath("$.text") { equals(SOURCE) }
            }
        }
        val outcome = replay(emptyList<TextEdit>(), input = input)

        assertThat(outcome.isSuccessful).describedAs(outcome.completion.toString()).isTrue()
        assertThat(events).containsExactly("open 1 $SOURCE", "format")
    }

    @Test
    fun `text returned by the formatter is never interpreted as scenario syntax`() {
        val literal = "println '{{unknown}} |^marker|'\n"
        val input = scenario {
            openDocument("Source.groovy", SOURCE, version = 7)
            formatting("Source.groovy", applyEdits = true)
        }
        val outcome = replay(listOf(replace(literal)), input = input)

        assertThat(outcome.isSuccessful).describedAs(outcome.completion.toString()).isTrue()
        assertThat(events).containsExactly("open 7 $SOURCE", "format", "change 8 $literal")
    }

    private fun assertFailed(outcome: ScenarioOutcome, id: String) {
        assertThat(outcome.observed.filter { it.status is ObservationStatus.Failed }.map { it.id })
            .describedAs(outcome.completion.toString()).containsExactly(id)
        assertThat(outcome.cleanup).isEqualTo(CleanupOutcome.Succeeded)
    }

    // Keep the real YAML steps from open through the final check, replacing only the server.
    private fun replay(
        vararg responses: Any?,
        input: ScenarioDefinition = definition,
        firstStatus: Int = SUCCESS,
        secondStatus: Int = NO_OP,
    ): ScenarioOutcome {
        val steps = input.scenario.steps.dropWhile { it !is ScenarioStep.OpenDocument }
            .takeWhile { it !is ScenarioStep.Shutdown }
        val session = mockk<LanguageServerSession>(relaxed = true)
        val client = HarnessLanguageClient()
        every { session.client } returns client
        val factory = mockk<LanguageServerSessionFactory>()
        every { factory.start(any(), any()) } returns session
        val documents = mockk<TextDocumentService>()
        every { session.server.textDocumentService } returns documents
        lateinit var uri: String
        every { documents.didOpen(any()) } answers {
            val document = firstArg<DidOpenTextDocumentParams>().textDocument
            uri = document.uri
            events.add("open ${document.version} ${document.text}")
        }
        every { documents.didChange(any()) } answers {
            val update = firstArg<DidChangeTextDocumentParams>()
            assertThat(update.textDocument.uri).isEqualTo(uri)
            assertThat(update.contentChanges.single().range).isNull()
            events.add("change ${update.textDocument.version} ${update.contentChanges.single().text}")
        }
        val replies = responses.iterator()
        val statuses = listOf(firstStatus, secondStatus).iterator()
        every { session.endpoint.request("textDocument/formatting", any()) } answers {
            val params = secondArg<RawJsonRpcParams>().json.jsonObject
            assertThat(params.getValue("textDocument").jsonObject.getValue("uri").jsonPrimitive.content).isEqualTo(uri)
            events.add("format")
            val status = statuses.next()
            // A different file and a definition event for this file cannot supply formatter status.
            client.telemetryEvent(formatterEvent("$uri.other", ERROR))
            client.telemetryEvent(mapOf("uri" to uri, "status" to ERROR, "reason" to "definition"))
            client.telemetryEvent(formatterEvent(uri, status))
            if (!statuses.hasNext() && status != NO_OP) {
                // A later good event must never hide a failure.
                client.telemetryEvent(formatterEvent(uri, NO_OP))
            }
            CompletableFuture.completedFuture(replies.next())
        }
        val replay = input.copy(scenario = input.scenario.copy(steps = steps))
        return ScenarioExecutor(factory).executeWithOutcome(replay)
    }

    private fun formatterEvent(uri: String, status: Int) =
        mapOf("uri" to uri, "status" to status, "ignoredOptions" to false)

    private fun edit(start: Int, end: Int, text: String) = TextEdit(Range(Position(0, start), Position(0, end)), text)

    private fun replace(text: String) = TextEdit(Range(Position(0, 0), Position(1, 0)), text)

    private companion object {
        // LSP4J serializes the server's FormatterStatus as a zero-based integer in telemetry/event.
        const val SUCCESS = 0
        const val NO_OP = 1
        const val REFUSED = 2
        const val ERROR = 3
        const val NOT_FOUND = 4

        val CHECKS = listOf("format.edits", "format.text", "format.success", "format.stable", "format.noOp")
        const val CLOSURE = "def doubled = [1, 2, 3].collect { a -> a * 2 }\n"
        const val SOURCE = "class FormatTest{def run(){println \"test\"}}\n"
        const val FORMATTED = "class FormatTest {\n    def run() {\n        println \"test\"\n    }\n}\n"
    }
}
