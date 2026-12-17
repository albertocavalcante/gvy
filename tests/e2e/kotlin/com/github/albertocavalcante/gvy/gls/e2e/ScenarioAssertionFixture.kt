// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.testing.client.HarnessLanguageClient
import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.spi.json.JsonSmartJsonProvider
import com.jayway.jsonpath.spi.mapper.JsonSmartMappingProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonElement
import org.assertj.core.api.Assertions.assertThat
import java.nio.file.Path

/** Runs the checked-in YAML oracle, without its xfail classifier or a server process. */
internal class ScenarioAssertionFixture(file: String, private val root: Path, source: String? = null) {
    val definition = ScenarioLoader().load(Path.of(resolveScenarioDir()).resolve(file))
    private val steps = definition.scenario.steps
    private val savedName =
        source ?: requireNotNull(steps.filterIsInstance<ScenarioStep.Assert>().singleOrNull()?.source) {
            "Expected one named assertion in $file or an explicit source"
        }
    private val producer = steps.singleOrNull { step ->
        when (step) {
            is ScenarioStep.SendRequest -> step.saveAs == savedName
            is ScenarioStep.WaitNotification -> step.saveAs == savedName
            else -> false
        }
    } ?: error("Expected one request or wait saving '$savedName' in $file")

    // A wait can have its own predicates without a separate assert step.
    private val assertion by lazy {
        val step = steps.filterIsInstance<ScenarioStep.Assert>().singleOrNull { it.source == savedName }
            ?: error("Expected one assertion for '$savedName' in $file")
        require(steps.indexOf(producer) < steps.indexOf(step)) { "Assertion precedes '$savedName' in $file" }
        require(step.checks.isNotEmpty()) { "Oracle controls need at least one check in $file" }
        step
    }

    init {
        ScenarioCheckValidation.validateStatic(definition.scenario)
    }

    val context by lazy { newContext(mockk()) }

    private fun newContext(session: LanguageServerSession): ScenarioContext {
        val context = ScenarioContext(
            definition = definition,
            session = session,
            workspace = ScenarioWorkspace(root),
            jsonPathConfig = Configuration.builder()
                .jsonProvider(JsonSmartJsonProvider())
                .mappingProvider(JsonSmartMappingProvider())
                .build(),
        )
        context.registerBuiltInVariables()
        definition.scenario.workspace?.files.orEmpty().forEach { (path, text) ->
            context.stripCursorMarkers(context.workspace.resolveUri(path), text)
        }
        return context
    }

    private fun save(response: Any?): JsonElement {
        val node = when (producer) {
            is ScenarioStep.WaitNotification -> JsonBridge.wrapJavaObject(response)
            else -> SdkResponseProjection.project(response)
        }
        context.saveResult(savedName, node)
        return node
    }

    /** Check one saved value independently of the predicates that selected it. */
    fun accepts(response: Any?) {
        save(response)
        AssertStepExecutor().execute(assertion, context, null)
    }

    /** Check only a required wait's predicates, even when no later assertion uses its result. */
    fun replayWait(publish: HarnessLanguageClient.() -> Unit): JsonElement {
        val replay = poll(publish)
        return replay.savedResults.getValue(savedName)
    }

    /** Check the assertion on the specific publication selected and saved by the wait. */
    fun replayNotification(publish: HarnessLanguageClient.() -> Unit) {
        AssertStepExecutor().execute(assertion, poll(publish), null)
    }

    private fun poll(publish: HarnessLanguageClient.() -> Unit): ScenarioContext {
        require(producer is ScenarioStep.WaitNotification) { "'$savedName' is not a saved notification" }
        require(!producer.optional) { "Replay needs a required wait for '$savedName'" }
        require(producer.checks.isNotEmpty()) { "Wait for '$savedName' has no checks" }

        // Each replay owns its queue. A candidate left by an earlier poll must never satisfy this one.
        val receiver = HarnessLanguageClient()
        val replay = newContext(mockk { every { client } returns receiver })
        receiver.publish()
        WaitNotificationStepExecutor().execute(producer.copy(timeoutMs = 0), replay, null)
        return replay
    }

    fun rejects(response: Any?) {
        val node = save(response)
        assertThat(assertion.checks.all { context.evaluateCheck(node, it, quiet = true) })
            .describedAs("The YAML oracle must reject the mutant response: %s", node)
            .isFalse()
    }

    fun classifyFailure(response: Any?): XfailDecision {
        val failure = try {
            accepts(response)
            null
        } catch (failure: AssertionError) {
            failure
        }
        return XfailOutcome.classify(requireNotNull(definition.scenario.xfail), definition.source, failure)
    }
}
