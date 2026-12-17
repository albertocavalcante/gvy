// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.services.CompilerAnalysis
import com.github.albertocavalcante.gvy.gls.services.DocumentAnalysisNotification
import com.github.albertocavalcante.gvy.gls.services.Health
import com.github.albertocavalcante.gvy.gls.services.StatusNotification
import com.github.albertocavalcante.gvy.gls.testing.client.HarnessLanguageClient
import com.github.albertocavalcante.gvy.gls.testing.client.NotificationJournal
import com.github.albertocavalcante.gvy.gls.testing.client.ScriptedClientResponses
import com.github.albertocavalcante.gvy.gls.testing.client.ScriptedWorkspaceFolder
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.lsp4j.ConfigurationItem
import org.eclipse.lsp4j.ConfigurationParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HarnessLanguageClientTest {
    @Test
    fun `analysis notifications enter the journal with their typed payload`() {
        val client = HarnessLanguageClient()
        val analysis =
            DocumentAnalysisNotification(
                "file:///A.groovy",
                1,
                7,
                "session",
                CompilerAnalysis(true, null, null),
                emptyList(),
            )
        client.documentAnalysis(analysis)
        val received = client.awaitNotificationDetailed("groovy/documentAnalysis", 0, { it == analysis })
        assertThat(received.envelope?.payload).isEqualTo(analysis)
        assertThat(client.awaitNotificationDetailed("groovy/documentAnalysis", 0, { true }).envelope).isNull()
    }

    @Test
    fun `default configuration returns one null per requested item`() {
        val client = HarnessLanguageClient()
        val config = ConfigurationParams(listOf(ConfigurationItem(), ConfigurationItem()))
        assertThat(client.configuration(config).join())
            .describedAs("Default configuration must preserve requested cardinality with null values")
            .containsExactly(JsonNull.INSTANCE, JsonNull.INSTANCE)
    }

    @Test
    fun `default message request declines even an offered action`() {
        val client = HarnessLanguageClient()
        val request = ShowMessageRequestParams().apply { actions = listOf(MessageActionItem("accept")) }
        assertThat(client.showMessageRequest(request).join())
            .describedAs("Default message response must decline rather than select an action")
            .isNull()
    }

    @Test
    fun `scripted responses are consumed in order and exhaustion fails`() {
        val policy = ScriptedClientResponses(
            workspaceFolders = listOf(listOf(ScriptedWorkspaceFolder("file:///one", "one"))),
            configurations = listOf(listOf(JsonPrimitive("first")), listOf(JsonPrimitive("second"))),
            messageActions = listOf("second", null),
        )
        val client = HarnessLanguageClient(policy)
        val request = ShowMessageRequestParams().apply {
            actions = listOf(MessageActionItem("first"), MessageActionItem("second"))
        }
        val config = ConfigurationParams(listOf(ConfigurationItem()))
        assertThat(client.workspaceFolders().join().map { it.uri }).containsExactly("file:///one")
        assertThatThrownBy { client.workspaceFolders().join() }
            .hasRootCauseInstanceOf(IllegalStateException::class.java)
        assertThat(client.configuration(config).join()).containsExactly(JsonPrimitive("first"))
        assertThat(client.configuration(config).join()).containsExactly(JsonPrimitive("second"))
        assertThatThrownBy { client.configuration(config).join() }
            .hasRootCauseInstanceOf(IllegalStateException::class.java)
        assertThat(client.showMessageRequest(request).join()).isSameAs(request.actions[1])
        assertThat(client.showMessageRequest(request).join()).isNull()
        assertThatThrownBy { client.showMessageRequest(request).join() }
            .hasRootCauseInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `invalid scripted cardinality and unoffered action fail without fabricating responses`() {
        val client = HarnessLanguageClient(
            ScriptedClientResponses(configurations = listOf(emptyList()), messageActions = listOf("missing")),
        )
        assertThatThrownBy { client.configuration(ConfigurationParams(listOf(ConfigurationItem()))).join() }
            .hasRootCauseInstanceOf(IllegalArgumentException::class.java)
        val request = ShowMessageRequestParams().apply { actions = listOf(MessageActionItem("offered")) }
        assertThatThrownBy { client.showMessageRequest(request).join() }
            .hasRootCauseInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { client.showMessageRequest(request).join() }
            .hasRootCauseInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `scripted response inputs are copied before callers can mutate them`() {
        val values = mutableListOf(JsonPrimitive("original"))
        val scripts = mutableListOf<List<JsonElement?>>(values)
        val policy = ScriptedClientResponses(configurations = scripts)
        values[0] = JsonPrimitive("changed")
        scripts.clear()
        val result = HarnessLanguageClient(policy)
            .configuration(ConfigurationParams(listOf(ConfigurationItem()))).join()
        assertThat(result).containsExactly(JsonPrimitive("original"))
    }

    @Test
    fun `unscripted channels use defaults while explicitly empty scripts fail`() {
        val client = HarnessLanguageClient(
            ScriptedClientResponses(configurations = listOf(listOf(JsonPrimitive("value")))),
        )
        assertThat(client.workspaceFolders().join()).isEmpty()
        assertThat(client.showMessageRequest(ShowMessageRequestParams()).join()).isNull()
        assertThat(client.configuration(ConfigurationParams(listOf(ConfigurationItem()))).join())
            .containsExactly(JsonPrimitive("value"))
        val exhausted = HarnessLanguageClient(ScriptedClientResponses(workspaceFolders = emptyList()))
        assertThatThrownBy { exhausted.workspaceFolders().join() }
            .hasRootCauseInstanceOf(IllegalStateException::class.java)
        assertThat(exhausted.configuration(ConfigurationParams(listOf(ConfigurationItem()))).join())
            .containsExactly(JsonNull.INSTANCE)
    }

    @Test
    fun `reusing a policy gives each client independent responses and mutable copies`() {
        val value = JsonObject().apply { addProperty("key", "original") }
        val policy = ScriptedClientResponses(
            configurations = listOf(listOf(value)),
            workspaceFolders = listOf(listOf(ScriptedWorkspaceFolder("file:///original", "original"))),
        )
        val first = HarnessLanguageClient(policy)
        val second = HarnessLanguageClient(policy)
        val params = ConfigurationParams(listOf(ConfigurationItem()))
        (first.configuration(params).join().single() as JsonObject).addProperty("key", "changed")
        first.workspaceFolders().join().single().uri = "file:///changed"
        assertThat(
            (second.configuration(params).join().single() as JsonObject)
                .get("key").asString,
        )
            .isEqualTo("original")
        assertThat(second.workspaceFolders().join().single().uri).isEqualTo("file:///original")
    }

    @Test
    fun `mutable scripted values and returned folders cannot change later replies`() {
        val value = JsonObject().apply { addProperty("key", "original") }
        val folder = ScriptedWorkspaceFolder("file:///original", "original")
        val policy = ScriptedClientResponses(
            configurations = listOf(listOf(value), listOf(value)),
            workspaceFolders = listOf(listOf(folder), listOf(folder)),
        )
        value.addProperty("key", "changed")
        val client = HarnessLanguageClient(policy)
        val params = ConfigurationParams(listOf(ConfigurationItem()))
        (client.configuration(params).join().single() as JsonObject).addProperty("key", "response changed")
        assertThat(
            (client.configuration(params).join().single() as JsonObject)
                .get("key").asString,
        )
            .isEqualTo("original")
        client.workspaceFolders().join().single().uri = "file:///changed"
        assertThat(client.workspaceFolders().join().single().uri).isEqualTo("file:///original")
    }

    @Test
    fun `duplicate offered titles are ambiguous and nullable configurations retain positions`() {
        val client = HarnessLanguageClient(
            ScriptedClientResponses(
                configurations = listOf(listOf(null, JsonPrimitive("value"))),
                messageActions = listOf("same"),
            ),
        )
        val params = ConfigurationParams(listOf(ConfigurationItem(), ConfigurationItem()))
        assertThat(client.configuration(params).join()).containsExactly(JsonNull.INSTANCE, JsonPrimitive("value"))
        val request = ShowMessageRequestParams().apply {
            actions = listOf(MessageActionItem("same"), MessageActionItem("same"))
        }
        assertThatThrownBy { client.showMessageRequest(request).join() }
            .hasRootCauseInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `readiness completes only after the server reports a quiescent healthy state`() {
        val client = HarnessLanguageClient()
        client.groovyStatus(StatusNotification(health = Health.Ok, quiescent = false))
        assertThat(client.readyFuture).isNotDone()
        client.groovyStatus(StatusNotification(health = Health.Ok, quiescent = true))
        assertThat(client.readyFuture.join()).isEqualTo(Unit)
    }

    @Test
    fun `readiness preserves the server error`() {
        val client = HarnessLanguageClient()
        client.groovyStatus(StatusNotification(health = Health.Error, message = "dependency resolution failed"))
        assertThatThrownBy { client.readyFuture.join() }.hasRootCauseMessage("dependency resolution failed")
    }

    @Test
    fun `wait evidence measures predicate work on the journal clock`() {
        var now = 0L
        val journal = NotificationJournal { now }
        journal.record("telemetry/event", "payload")

        val result = journal.await(
            method = "telemetry/event",
            timeoutMs = 0,
            predicate = {
                now += TimeUnit.MILLISECONDS.toNanos(37)
                false
            },
            earlySkipPredicate = null,
            afterSequence = 0,
        )

        assertThat(result.matchedMethodButFailed).hasSize(1)
        assertThat(result.elapsedMs).isEqualTo(37L)
    }

    @Test
    fun `a matched notification is consumed once`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("match")
        val first = client.awaitNotificationDetailed("telemetry/event", 0, { it == "match" })
        val second = client.awaitNotificationDetailed("telemetry/event", 0, { it == "match" })
        assertThat(first.envelope?.payload).isEqualTo("match")
        assertThat(second.envelope).isNull()
    }

    @Test
    fun `each candidate is evaluated only once per wait`() {
        val client = HarnessLanguageClient()
        repeat(QUEUE_SIZE) { client.telemetryEvent(it) }
        var evaluations = 0
        val result = client.awaitNotificationDetailed("telemetry/event", 0, {
            evaluations++
            false
        })
        assertThat(result.envelope).isNull()
        assertThat(result.matchedMethodButFailed).hasSize(QUEUE_SIZE)
        assertThat(evaluations).isEqualTo(QUEUE_SIZE)
    }

    @Test
    fun `old mismatches do not hide new arrivals in timeout evidence`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("old")
        var skipChecks = 0
        val result = client.awaitNotificationDetailed("telemetry/event", CALLBACK_WAIT_MS, { false }, {
            skipChecks++
            if (skipChecks == 1) client.telemetryEvent("new")
            skipChecks > 1
        })
        assertThat(result.receivedDuringWait.map { it.payload }).contains("old", "new")
    }

    @Test
    fun `arrivals during a predicate are retained even when the deadline has expired`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("old")
        val result = client.awaitNotificationDetailed("telemetry/event", 0, {
            client.telemetryEvent("new")
            false
        })
        assertThat(result.receivedDuringWait.map { it.payload }).contains("old", "new")
    }

    @Test
    fun `predicate exceptions are retained as mismatch reasons`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("candidate")
        val result = client.awaitNotificationDetailed("telemetry/event", 0, {
            throw IllegalArgumentException("invalid payload")
        })
        assertThat(result.envelope).isNull()
        assertThat(result.matchedMethodButFailed).singleElement()
            .extracting("reason").isEqualTo("invalid payload")
    }

    @Test
    fun `predicate evaluation does not prevent the server publishing another event`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("candidate")
        val publisher = Executors.newSingleThreadExecutor()
        try {
            val result = client.awaitNotificationDetailed("telemetry/event", 0, {
                publisher.submit { client.telemetryEvent("arrived") }.get(1, TimeUnit.SECONDS)
                true
            })
            assertThat(result.envelope?.payload).isEqualTo("candidate")
        } finally {
            publisher.shutdownNow()
            assertThat(publisher.awaitTermination(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun `checkpoint waits ignore historical matches and keep events arriving before the wait`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("old")
        val checkpoint = client.notificationCheckpoint()
        client.telemetryEvent("new")
        val result = client.awaitNotificationDetailed("telemetry/event", 0, { true }, afterSequence = checkpoint)
        assertThat(result.envelope?.payload).isEqualTo("new")
        assertThat(client.notificationCheckpoint()).isGreaterThan(checkpoint)
        assertThat(client.awaitNotificationDetailed("telemetry/event", 0, { true }).envelope?.payload).isEqualTo("old")
    }

    @Test
    fun `a checkpoint cannot be satisfied by a historical notification alone`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("old")
        val result = client.awaitNotificationDetailed(
            "telemetry/event",
            0,
            { true },
            afterSequence = client.notificationCheckpoint(),
        )
        assertThat(result.envelope).isNull()
        assertThat(result.matchedMethodButFailed).isEmpty()
    }

    @Test
    fun `a cancelled predicate cancels the wait`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("candidate")
        assertThatThrownBy {
            client.awaitNotificationDetailed("telemetry/event", 0, { throw CancellationException("cancelled") })
        }.isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `an interrupted predicate stops the wait and preserves the interrupt`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("candidate")
        try {
            assertThatThrownBy {
                client.awaitNotificationDetailed("telemetry/event", 0, {
                    Thread.currentThread().interrupt()
                    CountDownLatch(1).await()
                    false
                })
            }.isInstanceOf(InterruptedException::class.java)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `a checkpoint from outside this journal sequence is rejected`() {
        val client = HarnessLanguageClient()
        assertThatThrownBy {
            client.awaitNotificationDetailed("telemetry/event", 0, { true }, afterSequence = -1)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            client.awaitNotificationDetailed("telemetry/event", 0, { true }, afterSequence = 1)
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `competing waits cannot consume the same envelope twice`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("candidate")
        val evaluated = CountDownLatch(2)
        val waiters = Executors.newFixedThreadPool(2)
        try {
            val results = List(2) {
                waiters.submit<Any?> {
                    client.awaitNotificationDetailed("telemetry/event", 0, {
                        evaluated.countDown()
                        check(evaluated.await(2, TimeUnit.SECONDS)) {
                            "The other waiter did not evaluate its candidate"
                        }
                        true
                    }).envelope?.payload
                }
            }.map { it.get(FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            assertThat(results).containsExactlyInAnyOrder("candidate", null)
        } finally {
            waiters.shutdownNow()
            assertThat(waiters.awaitTermination(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun `peeking does not hold the publisher lock or consume a match`() {
        val client = HarnessLanguageClient()
        client.telemetryEvent("candidate")
        val publisher = Executors.newSingleThreadExecutor()
        try {
            assertThat(
                client.peekNotification("telemetry/event") {
                    publisher.submit { client.telemetryEvent("arrived") }.get(1, TimeUnit.SECONDS)
                    true
                },
            ).isTrue()
            assertThat(client.awaitNotificationDetailed("telemetry/event", 0, { true }).envelope?.payload)
                .isEqualTo("candidate")
        } finally {
            publisher.shutdownNow()
            assertThat(publisher.awaitTermination(2, TimeUnit.SECONDS)).isTrue()
        }
    }

    private companion object {
        const val QUEUE_SIZE = 32
        const val CALLBACK_WAIT_MS = 20L
        const val FUTURE_TIMEOUT_SECONDS = 3L
    }
}
