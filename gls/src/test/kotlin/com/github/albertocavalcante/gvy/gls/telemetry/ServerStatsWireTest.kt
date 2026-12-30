// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.telemetry

import com.github.albertocavalcante.gvy.gls.GroovyLanguageServer
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ServerStatsWireTest {
    @Test
    fun `request respects initialization and shutdown`() {
        val server = GroovyLanguageServer(exitProcess = {})
        val before = assertFailsWith<ExecutionException> { server.serverStats().get() }.cause as ResponseErrorException
        assertEquals(ResponseErrorCode.ServerNotInitialized.value, before.responseError.code)
        server.initialize(InitializeParams().apply { capabilities = ClientCapabilities() }).join()
        val stats = server.serverStats().join().asJsonObject
        assertEquals(1, stats.get("schemaVersion").asInt)
        val shutdown = server.shutdown()
        val after = assertFailsWith<ExecutionException> { server.serverStats().get() }.cause as ResponseErrorException
        assertEquals(ResponseErrorCode.InvalidRequest.value, after.responseError.code)
        shutdown.get(30, TimeUnit.SECONDS)
    }

    @Test
    fun `actual server codec answers with compilation totals and a completed initialize phase`() {
        val server = GroovyLanguageServer(exitProcess = {})
        server.initialize(InitializeParams().apply { capabilities = ClientCapabilities() }).join()
        val body = """{"jsonrpc":"2.0","id":1,"method":"groovy/serverStats"}"""
        val frame = "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n$body"
        val output = ByteArrayOutputStream()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val launcher = Launcher.Builder<LanguageClient>()
                .setLocalService(server)
                .setRemoteInterface(LanguageClient::class.java)
                .setInput(ByteArrayInputStream(frame.toByteArray(Charsets.UTF_8)))
                .setOutput(output)
                .setExecutorService(executor)
                .create()
            launcher.startListening().get(10, TimeUnit.SECONDS)
            val wire = output.toString(Charsets.UTF_8)
            val json = JsonParser.parseString(wire.substringAfter("\r\n\r\n")).asJsonObject
            val result = json.getAsJsonObject("result")

            assertEquals(
                setOf(
                    "schemaVersion",
                    "build",
                    "startup",
                    "compilation",
                    "cache",
                    "semanticDb",
                    "workspace",
                    "requests",
                ),
                result.keySet(),
            )
            assertEquals("completed", phase(result, "lsp.initialize").get("status").asString)
            val compilation = result.getAsJsonObject("compilation")
            assertEquals(
                setOf(
                    "parseDispatches",
                    "workspaceSourceEntries",
                    "openSourceEntries",
                    "measuredDispatches",
                    "dispatchCoverage",
                    "compilerInternalsCovered",
                ),
                compilation.keySet(),
            )
            val coverage = compilation.getAsJsonObject("dispatchCoverage")
            val counts = setOf("inFlight", "cancelled", "failed", "missing", "invalid", "workerChanges")
            assertEquals(counts + "overflowed", coverage.keySet())
            counts.forEach { assertEquals(0L, coverage.get(it).asLong) }
            assertEquals(false, coverage.get("overflowed").asBoolean)
            assertEquals(0L, compilation.get("measuredDispatches").asLong)
            assertEquals(false, compilation.get("compilerInternalsCovered").asBoolean)
            assertEquals(null, compilation.get("compilerWork"))
            assertInitialRuntimeSections(result)
        } finally {
            executor.shutdownNow()
            server.shutdown().get(30, TimeUnit.SECONDS)
        }
    }

    private fun assertInitialRuntimeSections(result: JsonObject) {
        val cache = result.getAsJsonObject("cache")
        assertEquals(setOf("size", "maxEntries", "hits", "misses", "evictions", "hitRate"), cache.keySet())
        assertEquals(0, cache.get("size").asInt)
        assertEquals(0.0, cache.get("hitRate").asDouble)

        val semanticDb = result.getAsJsonObject("semanticDb")
        assertEquals(setOf("documentCount", "symbolCount", "occurrenceCount"), semanticDb.keySet())
        assertEquals(0, semanticDb.get("documentCount").asInt)
        assertEquals(0, semanticDb.get("symbolCount").asInt)
        assertEquals(0, semanticDb.get("occurrenceCount").asInt)

        val workspace = result.getAsJsonObject("workspace")
        assertEquals(
            setOf("openDocumentCount", "classpathEntryCount", "dependencyResolutionStatus"),
            workspace.keySet(),
        )
        assertEquals(0, workspace.get("openDocumentCount").asInt)
        assertEquals(0, workspace.get("classpathEntryCount").asInt)
        assertEquals("not_started", workspace.get("dependencyResolutionStatus").asString)

        val requests = result.getAsJsonObject("requests")
        assertEquals(setOf("totalRequests", "slowRequests", "maxDurationMs"), requests.keySet())
        assertEquals(0L, requests.get("totalRequests").asLong)
        assertEquals(0L, requests.get("slowRequests").asLong)
        assertEquals(0L, requests.get("maxDurationMs").asLong)
    }

    @Test
    fun `a server without a workspace skips the five workspace phases`() {
        val server = GroovyLanguageServer(exitProcess = {})
        try {
            server.initialize(InitializeParams().apply { capabilities = ClientCapabilities() }).join()
            server.initialized(InitializedParams())

            val result = server.serverStats().join().asJsonObject

            val workspacePhases = StartupPhase.entries.filter { it != StartupPhase.LSP_INITIALIZE }
            assertEquals(5, workspacePhases.size)
            workspacePhases.forEach { phase ->
                assertEquals("skipped", phase(result, phase.wireName).get("status").asString, phase.wireName)
            }
        } finally {
            server.shutdown().get(30, TimeUnit.SECONDS)
        }
    }

    private fun phase(result: JsonObject, name: String): JsonObject = result.getAsJsonObject("startup")
        .getAsJsonArray("phases")
        .map { it.asJsonObject }
        .single { it.get("name").asString == name }
}
