// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.TextDocumentSyncKind
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal data class HighlightBuffer(val id: String, val versions: List<String>)

private data class Sample(
    val request: HighlightRequest,
    val elapsedNanos: Long,
    val tokens: List<DecodedSemanticToken>,
)

/** Retain after cleanup, preserving an earlier replay or audit failure if the private write also fails. */
internal fun <T> captureHighlightSession(
    session: LanguageServerSession,
    audit: () -> Unit,
    retain: () -> Unit,
    listenerTimeout: Duration = Duration.ofSeconds(5),
    replay: () -> T,
): T = AutoCloseable { retain() }.use {
    val answer = session.use {
        val result = replay()
        session.awaitListener(listenerTimeout)
        result
    }
    audit()
    answer
}

/** Runs real serial requests. Wire order alone cannot establish which version was current at completion. */
internal class HighlightReplay {
    private val launch = verifiedRecoveryLaunch()

    fun run(name: String, buffers: List<HighlightBuffer>): List<List<DecodedSemanticToken>> {
        val workspace = ScenarioWorkspace(Files.createTempDirectory("gvy-highlight-"))
        AutoCloseable { workspace.cleanup() }.use {
            val config = ServerConfig(env = mapOf("GRADLE_USER_HOME" to workspace.rootDir.resolve("gradle").toString()))
            val session = LanguageServerSessionFactory(
                packagedLaunch = launch,
                evidencePolicy = SessionEvidencePolicy.Private,
            ).start(config, "highlight-$name")
            val trace = SessionTrace(session, workspace)
            return captureHighlightSession(session, trace::audit, { trace.retain(name) }) {
                trace.initialize(launch)
                val answers = buffers.flatMap { trace.replay(it) }
                await(session.server.shutdown())
                session.exit()
                answers
            }
        }
    }

    private class SessionTrace(val session: LanguageServerSession, val workspace: ScenarioWorkspace) {
        private val events = mutableListOf<HighlightEvent>()
        private val samples = mutableListOf<Sample>()
        private val observations = mutableListOf<JsonObject>()
        private val evidence = mutableMapOf<String, JsonElement>()
        private val documents = mutableMapOf<String, HighlightTimeline>()
        private lateinit var initialized: InitializeResult

        fun initialize(launch: PackagedLaunch) {
            evidence["launch"] = JsonBridge.toJsonElement(checkNotNull(session.runtimeEvidence))
            val params = buildJsonObject {
                put("capabilities", capabilities)
                put(
                    "workspaceFolders",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("uri", workspace.rootUri)
                                put("name", "highlight")
                            },
                        )
                    },
                )
            }
            initialized = await(session.endpoint.request("initialize", RawJsonRpcParams(params))) as InitializeResult
            evidence["initialize"] = SdkResponseProjection.unwrappedValue(initialized)
            val server = initialized.capabilities
            require(server.semanticTokensProvider.full.left == true) { "Expected full token support" }
            require(server.textDocumentSync.left == TextDocumentSyncKind.Full) { "Expected full document changes" }
            val facts = JsonBridge.toJsonElement(await(session.groovyServer.runtimeFacts())).jsonObject
            evidence["runtimeFacts"] = facts
            val build = facts.getValue("build").jsonObject
            val runtime = facts.getValue("runtime").jsonObject
            require(build["commit"] == JsonPrimitive(launch.expectedSource.commit))
            require(build["dirty"] == JsonPrimitive(false))
            require(runtime.getValue("processId").jsonPrimitive.long == checkNotNull(session.process).pid())
            require(runtime.getValue("maxHeapBytes").jsonPrimitive.long in 1..256L * 1024 * 1024)
            session.server.initialized(InitializedParams())
            await(session.client.readyFuture)
        }

        fun replay(buffer: HighlightBuffer): List<List<DecodedSemanticToken>> {
            val uri = workspace.resolveUri(buffer.id + ".groovy")
            val timeline = documents.getOrPut(uri) {
                val server = initialized.capabilities
                HighlightTimeline(uri, server.semanticTokensProvider.legend, server.positionEncoding)
            }
            val settled = buffer.versions.mapIndexed { index, text ->
                val source = ColdRecoverySource(uri, index + 1, text)
                update(timeline, source)
                observe(buffer.id, source, timeline)
            }
            notify("didClose", document(uri))
            timeline.close()
            return settled
        }

        private fun update(timeline: HighlightTimeline, source: ColdRecoverySource) {
            val opening = source.version == 1
            val params = buildJsonObject {
                put(
                    "textDocument",
                    buildJsonObject {
                        put("uri", source.uri)
                        put("version", source.version)
                        if (opening) {
                            put("languageId", "groovy")
                            put("text", source.text)
                        }
                    },
                )
                if (!opening) {
                    put("contentChanges", buildJsonArray { add(buildJsonObject { put("text", source.text) }) })
                }
            }
            if (opening) {
                notify("didOpen", params)
                timeline.open(source.text)
            } else {
                notify("didChange", params)
                timeline.change(source.text)
            }
        }

        private fun observe(
            id: String,
            source: ColdRecoverySource,
            timeline: HighlightTimeline,
        ): List<DecodedSemanticToken> {
            val start = samples.size
            val first = request(timeline, source.uri)
            val diagnostics = buildJsonObject {
                put("uri", source.uri)
                put("version", source.version)
            }
            val terminal = SdkResponseProjection.unwrappedValue(
                await(session.endpoint.request("groovy/awaitDiagnostics", RawJsonRpcParams(diagnostics))),
            ).jsonObject
            ColdRecoveryAssertions.diagnostics(terminal, source)
            val settled = request(timeline, source.uri)
            val repeat = request(timeline, source.uri)
            require(settled == repeat && settled.isNotEmpty()) { "Missing or unstable settled response" }
            val generation = samples[start].request.generation
            val comparison = highlightSample(first, settled)
            println("Highlight $id v${source.version} open $generation $comparison")
            observations += buildJsonObject {
                put("case", id)
                put("comparison", comparison)
                put("first", start)
                put("firstNonempty", if (first.isEmpty()) start + 1 else start)
                put("settled", start + 1)
                put("confirmation", start + 2)
                put("diagnostics", terminal)
            }
            return settled
        }

        private fun notify(method: String, params: JsonObject) {
            val event = HighlightEvent("textDocument/$method", params)
            session.endpoint.notify(event.method, RawJsonRpcParams(params))
            events += event
        }

        private fun request(timeline: HighlightTimeline, uri: String): List<DecodedSemanticToken> {
            val method = "textDocument/semanticTokens/full"
            val params = document(uri)
            val request = timeline.issue()
            val start = System.nanoTime()
            val response = await(session.endpoint.request(method, RawJsonRpcParams(params)))
            val elapsed = System.nanoTime() - start
            val result = SdkResponseProjection.unwrappedValue(response)
            events += HighlightEvent(method, params, result)
            val tokens = timeline.answer(request, result)
            samples += Sample(request, elapsed, tokens)
            return tokens
        }

        fun audit() {
            val wire = checkNotNull(session.snapshotWireEvidence())
            val bindings = HighlightWire.bind(wire, events)
            require(bindings.size == samples.size && samples.size == observations.size * 3)
            for ((binding, sample) in bindings.zip(samples)) {
                val request = sample.request
                val entry = binding.jsonObject
                require(entry["uri"] == JsonPrimitive(request.uri))
                require(entry["generation"] == JsonPrimitive(request.generation))
                require(entry["clientVersion"] == JsonPrimitive(request.version))
                require(entry["sourceHash"] == JsonPrimitive(request.sourceHash))
            }
            evidence["bindings"] = bindings
        }

        // Outside test-results and CI artifacts. No raw wire or workspace path goes to the console.
        fun retain(name: String) {
            val root = System.getenv("GVY_HIGHLIGHT_CAPTURE_DIR")?.let { Path.of(it) } ?: return
            val payload = buildJsonObject {
                put("version", 1)
                put("session", name)
                put("observations", JsonArray(observations))
                put("samples", JsonBridge.toJsonElement(samples))
                put("wire", JsonBridge.toJsonElement(session.snapshotWireEvidence()))
                put("stderr", JsonBridge.toJsonElement(session.snapshotStderrEvidence()))
                put("evidence", JsonObject(evidence))
                put("audited", "bindings" in evidence)
            }
            retainHighlight(root, name, payload.toString())
        }

        private fun document(uri: String): JsonObject = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", uri) })
        }
    }

    private companion object {
        val capabilities = Json.parseToJsonElement(
            """
            {
              "general":{"positionEncodings":["utf-16"]},
              "textDocument":{"semanticTokens":{
                "requests":{"full":true}, "formats":["relative"],
                "overlappingTokenSupport":false, "multilineTokenSupport":false,
                "tokenTypes":["namespace","type","class","enum","interface","struct","typeParameter","parameter",
                  "variable","property","enumMember","event","function","method","macro","keyword","modifier",
                  "comment","string","number","regexp","operator","decorator"],
                "tokenModifiers":["declaration","definition","readonly","static","deprecated","abstract","async",
                  "modification","documentation","defaultLibrary","unnecessary"]
              }}
            }
            """.trimIndent(),
        )

        fun <T> await(future: CompletableFuture<T>): T = try {
            future.get(30, TimeUnit.SECONDS)
        } finally {
            if (!future.isDone) future.cancel(true)
        }
    }
}
