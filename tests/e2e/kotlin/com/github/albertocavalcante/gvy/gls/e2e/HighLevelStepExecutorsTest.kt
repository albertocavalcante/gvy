// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.spi.json.JsonSmartJsonProvider
import com.jayway.jsonpath.spi.mapper.JsonSmartMappingProvider
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

class HighLevelStepExecutorsTest {
    @TempDir
    lateinit var workspaceRoot: Path

    @TestFactory
    fun `high level steps send their complete request without checks`(): List<DynamicTest> = cases().map { case ->
        dynamicTest("${case.method}: ${case.variant}") {
            val fixture = fixture(case, CompletableFuture.completedFuture<Any?>(case.response))

            case.execute(emptyList(), fixture.context)

            assertThat(fixture.params.captured.json).isEqualTo(case.expectedParams)
            assertThat(fixture.context.lastResult).isEqualTo(case.expectedResponse)
            verify(exactly = 1) { fixture.session.endpoint.request(case.method, any()) }
        }
    }

    @TestFactory
    fun `high level checks observe the current response through the assertion boundary`(): List<DynamicTest> =
        cases().map { case ->
            dynamicTest("${case.method}: ${case.variant}") {
                val fixture = fixture(case, CompletableFuture.completedFuture<Any?>(case.response))
                val check = equalsCheck(case.expectedResponse).copy(
                    id = "retained-result",
                    message = "response must match the current request",
                    xfail = Xfail(809, "named metadata control", "response mismatch"),
                )
                var observed = 0
                fixture.context.namedAssertion = { actual, evaluate ->
                    observed++
                    assertThat(actual).isSameAs(check)
                    assertThat(actual.id).isEqualTo("retained-result")
                    assertThat(actual.message).isEqualTo("response must match the current request")
                    assertThat(actual.xfail).isSameAs(check.xfail)
                    evaluate()
                }

                case.execute(listOf(check), fixture.context)

                assertThat(observed).isEqualTo(1)
                assertThat(fixture.context.lastResult).isEqualTo(case.expectedResponse)
            }
        }

    @TestFactory
    fun `high level steps reject a wrong response check`(): List<DynamicTest> = cases().map { case ->
        dynamicTest("${case.method}: ${case.variant}") {
            val fixture = fixture(case, CompletableFuture.completedFuture<Any?>(case.response))

            assertThatThrownBy {
                case.execute(listOf(equalsCheck(JsonPrimitive("wrong result"))), fixture.context)
            }.isInstanceOf(AssertionError::class.java)
        }
    }

    @TestFactory
    fun `high level steps preserve a null response for checks`(): List<DynamicTest> = cases().map { case ->
        dynamicTest("${case.method}: ${case.variant}") {
            val fixture = fixture(case, CompletableFuture.completedFuture<Any?>(null))

            case.execute(listOf(equalsCheck(JsonNull)), fixture.context)

            assertThat(fixture.context.lastResult).isEqualTo(JsonNull)
        }
    }

    @TestFactory
    fun `endpoint failures prevent assertion and result publication`(): List<DynamicTest> = cases().map { case ->
        dynamicTest("${case.method}: ${case.variant}") {
            val failure = IOException("endpoint failed")
            val future = CompletableFuture<Any?>().apply { completeExceptionally(failure) }
            val fixture = fixture(case, future)
            fixture.context.namedAssertion = { _, _ -> error("assertion ran after endpoint failure") }

            assertThatThrownBy {
                case.execute(listOf(equalsCheck(case.expectedResponse)), fixture.context)
            }.isInstanceOf(ExecutionException::class.java).hasCause(failure)
            assertThat(fixture.context.lastResult).isEqualTo(PRIOR_RESULT)
        }
    }

    @TestFactory
    fun `endpoint cancellation retains its identity without assertion or result publication`(): List<DynamicTest> =
        cases().map { case ->
            dynamicTest("${case.method}: ${case.variant}") {
                val cancelled = CancellationException("endpoint cancelled")
                val future = CompletableFuture<Any?>().apply { completeExceptionally(cancelled) }
                val fixture = fixture(case, future)
                fixture.context.namedAssertion = { _, _ -> error("assertion ran after endpoint cancellation") }

                assertThatThrownBy {
                    case.execute(listOf(equalsCheck(case.expectedResponse)), fixture.context)
                }.isSameAs(cancelled)
                assertThat(fixture.context.lastResult).isEqualTo(PRIOR_RESULT)
            }
        }

    private fun fixture(case: StepCase, response: CompletableFuture<Any?>): Fixture {
        val session = mockk<LanguageServerSession>(relaxed = true)
        val params = slot<RawJsonRpcParams>()
        every { session.endpoint.request(case.method, capture(params)) } returns response
        val context = ScenarioContext(
            definition = mockk(relaxed = true),
            session = session,
            workspace = ScenarioWorkspace(workspaceRoot),
            jsonPathConfig = Configuration.builder()
                .jsonProvider(JsonSmartJsonProvider())
                .mappingProvider(JsonSmartMappingProvider())
                .build(),
        )
        context.lastResult = PRIOR_RESULT
        return Fixture(session, context, params)
    }

    private fun cases(): List<StepCase> {
        val uri = workspaceRoot.resolve(SOURCE).toUri().toString()
        val document = """"textDocument":{"uri":"$uri"}"""
        val edit = TextEdit(Range(Position(0, 0), Position(0, 1)), "fixed")
        val editJson = """
            {"range":{"start":{"line":0,"character":0},"end":{"line":0,"character":1}},"newText":"fixed"}
        """.trimIndent()
        return listOf(
            StepCase(
                "textDocument/completion",
                json("""{$document,"position":{"line":2,"character":3}}"""),
                Either.forRight<List<CompletionItem>, CompletionList>(
                    CompletionList(false, listOf(CompletionItem("candidate"))),
                ),
                json("""{"isIncomplete":false,"items":[{"label":"candidate"}]}"""),
                variant = "completion list",
            ) { checks, context ->
                CompletionStepExecutor().execute(
                    ScenarioStep.Completion(path = SOURCE, line = 2, character = 3, checks = checks),
                    context,
                )
            },
            completionItemsCase(document),
            codeActionCase(document),
            StepCase(
                "textDocument/formatting",
                json("""{$document,"options":{"tabSize":2,"insertSpaces":false}}"""),
                listOf(edit),
                json("""[$editJson]"""),
            ) { checks, context ->
                FormattingStepExecutor().execute(
                    ScenarioStep.Formatting(path = SOURCE, tabSize = 2, insertSpaces = false, checks = checks),
                    context,
                )
            },
            StepCase(
                "textDocument/rename",
                json("""{$document,"position":{"line":5,"character":7},"newName":"renamedValue"}"""),
                WorkspaceEdit(mapOf(uri to listOf(edit))),
                json("""{"changes":{"$uri":[$editJson]}}"""),
            ) { checks, context ->
                RenameStepExecutor().execute(
                    ScenarioStep.Rename(
                        path = SOURCE,
                        line = 5,
                        character = 7,
                        newName = "renamedValue",
                        checks = checks,
                    ),
                    context,
                )
            },
        )
    }

    private fun completionItemsCase(document: String): StepCase = StepCase(
        "textDocument/completion",
        json("""{$document,"position":{"line":2,"character":3}}"""),
        Either.forLeft<List<CompletionItem>, CompletionList>(listOf(CompletionItem("candidate"))),
        json("""{"dataOrigin":"left","items":[{"label":"candidate"}]}"""),
        variant = "item array",
    ) { checks, context ->
        CompletionStepExecutor().execute(
            ScenarioStep.Completion(path = SOURCE, line = 2, character = 3, checks = checks),
            context,
        )
    }

    private fun codeActionCase(document: String): StepCase = StepCase(
        "textDocument/codeAction",
        json(
            """
            {$document,"range":{"start":{"line":1,"character":2},"end":{"line":3,"character":4}},
            "context":{"diagnostics":[]}}
            """.trimIndent(),
        ),
        listOf(
            Either.forLeft<Command, CodeAction>(Command("Run", "run.command")),
            Either.forRight<Command, CodeAction>(CodeAction("Rewrite")),
        ),
        json(
            """
            [{"left":{"title":"Run","command":"run.command"}},{"right":{"title":"Rewrite"}}]
            """.trimIndent(),
        ),
    ) { checks, context ->
        CodeActionStepExecutor().execute(
            ScenarioStep.CodeAction(
                path = SOURCE,
                range = TestRange(TestPosition(1, 2), TestPosition(3, 4)),
                checks = checks,
            ),
            context,
        )
    }

    private fun equalsCheck(expected: JsonElement) =
        JsonCheck("$", JsonExpectation(type = ExpectationType.EQUALS, value = expected))

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private data class Fixture(
        val session: LanguageServerSession,
        val context: ScenarioContext,
        val params: CapturingSlot<RawJsonRpcParams>,
    )

    private data class StepCase(
        val method: String,
        val expectedParams: JsonElement,
        val response: Any,
        val expectedResponse: JsonElement,
        val variant: String = "default",
        val execute: (List<JsonCheck>, ScenarioContext) -> Unit,
    )

    private companion object {
        const val SOURCE = "src/Main.groovy"
        val PRIOR_RESULT = JsonPrimitive("previous result")
    }
}
