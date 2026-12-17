// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest

internal data class HighlightEvent(val method: String, val params: JsonObject, val result: JsonElement? = null)

/** Binds authored lifecycle events to lossless wire frames; cross-stream timing is a client obligation. */
internal object HighlightWire {
    private val methods = setOf(
        "textDocument/didOpen",
        "textDocument/didChange",
        "textDocument/didClose",
        "textDocument/semanticTokens/full",
    )
    private data class Source(val generation: Int, val version: Int, val text: String)

    fun bind(snapshot: WireEvidenceSnapshot, expected: List<HighlightEvent>): JsonArray {
        require(snapshot.received.endOfInputObserved) { "Server output EOF was not observed" }
        val sent = ColdRecoveryWire.frames(snapshot.transmitted)
        val received = ColdRecoveryWire.frames(snapshot.received)
        val selected = sent.withIndex().filter { frame ->
            methods.any { frame.value["method"] == JsonPrimitive(it) }
        }
        require(expected.isNotEmpty()) { "Empty lifecycle trace" }
        require(selected.size == expected.size) { "Lifecycle frame count differs" }
        val open = mutableMapOf<String, Source>()
        val generations = mutableMapOf<String, Int>()
        val ids = mutableSetOf<JsonElement>()
        val responseIndexes = mutableListOf<Int>()
        val bindings = buildJsonArray {
            selected.zip(expected).forEach { (frame, event) ->
                val message = frame.value
                require(event.method in methods) { "Unsupported lifecycle method" }
                require(message["jsonrpc"] == JsonPrimitive("2.0")) { "Invalid outgoing JSON-RPC version" }
                require(message["params"] == event.params) { "Outgoing parameters differ" }
                require(message["method"] == JsonPrimitive(event.method)) { "Outgoing method differs" }
                val doc = event.params["textDocument"] as? JsonObject
                    ?: throw IllegalArgumentException("Missing document")
                val uri = string(doc, "uri")
                when (event.method) {
                    "textDocument/didOpen" -> {
                        require(event.result == null && !message.containsKey("id")) { "Invalid open notification" }
                        require(uri !in open) { "Document is already open" }
                        val generation = (generations[uri] ?: 0) + 1
                        generations[uri] = generation
                        val text = string(doc, "text")
                        require('\r' !in text) { "Only LF source is supported" }
                        open[uri] = Source(generation, integer(doc, "version"), text)
                    }
                    "textDocument/didChange" -> {
                        require(event.result == null && !message.containsKey("id")) { "Invalid change notification" }
                        val old = requireNotNull(open[uri]) { "Change targets a closed document" }
                        val version = integer(doc, "version")
                        require(version > old.version) { "Document version did not advance" }
                        val changes = event.params["contentChanges"] as? JsonArray
                            ?: throw IllegalArgumentException("Missing changes")
                        require(changes.isNotEmpty()) { "Empty changes" }
                        val text = changes.fold(old.text) { current, value ->
                            val change = value as? JsonObject ?: throw IllegalArgumentException("Invalid change")
                            applyChange(current, change)
                        }
                        open[uri] = old.copy(version = version, text = text)
                    }
                    "textDocument/didClose" -> {
                        require(event.result == null && !message.containsKey("id")) { "Invalid close notification" }
                        require(open.remove(uri) != null) { "Close targets a closed document" }
                    }
                    else -> {
                        val source = requireNotNull(open[uri]) { "Request targets a closed document" }
                        val result = requireNotNull(event.result) { "Request has no expected result" }
                        val id = message["id"] as? JsonPrimitive ?: throw IllegalArgumentException("Missing request ID")
                        require(id.isString || id.content.matches(Regex("-?(0|[1-9][0-9]*)"))) { "Invalid ID" }
                        require(ids.add(id)) { "Repeated highlight request ID" }
                        require(sent.count { it.containsKey("method") && it["id"] == id } == 1) {
                            "Request ID collision"
                        }
                        val matches = received.withIndex().filter {
                            !it.value.containsKey("method") && it.value["id"] == id
                        }
                        require(matches.size == 1) { "Missing or duplicate response" }
                        val response = matches.single()
                        require(response.value["jsonrpc"] == JsonPrimitive("2.0")) {
                            "Invalid response JSON-RPC version"
                        }
                        require(!response.value.containsKey("error")) { "Request failed" }
                        require(response.value.containsKey("result") && response.value["result"] == result) {
                            "Response result differs"
                        }
                        require(responseIndexes.lastOrNull()?.let { response.index > it } != false) {
                            "Responses are out of request order"
                        }
                        responseIndexes.add(response.index)
                        val hash = MessageDigest.getInstance("SHA-256").digest(source.text.toByteArray(Charsets.UTF_8))
                            .joinToString("") { "%02x".format(it) }
                        add(
                            buildJsonObject {
                                put("requestId", id)
                                put("outgoingIndex", frame.index)
                                put("responseIndex", response.index)
                                put("uri", uri)
                                put("generation", source.generation)
                                put("clientVersion", source.version)
                                put("sourceHash", hash)
                                put("result", result)
                            },
                        )
                    }
                }
            }
        }
        require(open.isEmpty()) { "Documents remain open" }
        require(ids.isNotEmpty()) { "Trace contains no requests" }
        return bindings
    }

    private fun string(obj: JsonObject, key: String): String {
        val value = obj[key] as? JsonPrimitive ?: throw IllegalArgumentException("Missing $key")
        require(value.isString) { "Expected string $key" }
        return requireNotNull(value.contentOrNull)
    }

    private fun integer(obj: JsonObject, key: String): Int {
        val value = obj[key] as? JsonPrimitive ?: throw IllegalArgumentException("Missing $key")
        require(!value.isString && value.content.matches(Regex("-?(0|[1-9][0-9]*)"))) {
            "Expected canonical integer $key"
        }
        return value.content.toIntOrNull() ?: throw IllegalArgumentException("Invalid $key")
    }

    private fun applyChange(text: String, change: JsonObject): String {
        val replacement = string(change, "text")
        require('\r' !in replacement) { "Only LF changes are supported" }
        val range = change["range"] ?: return replacement
        require(range is JsonObject) { "Invalid range" }
        val start = range["start"] as? JsonObject ?: throw IllegalArgumentException("Missing start")
        val end = range["end"] as? JsonObject ?: throw IllegalArgumentException("Missing end")
        val line = integer(start, "line")
        require(line >= 0 && integer(end, "line") == line) { "Range must be on one line" }
        val lines = text.split('\n')
        require(line < lines.size) { "Line is outside source" }
        val from = integer(start, "character")
        val to = integer(end, "character")
        val current = lines[line]
        require(from >= 0 && from <= to && to <= current.length) { "Range is outside source" }
        fun splits(offset: Int) = offset > 0 &&
            offset < current.length &&
            current[offset - 1].isHighSurrogate() &&
            current[offset].isLowSurrogate()
        require(!splits(from) && !splits(to)) { "Range splits a surrogate pair" }
        val base = lines.take(line).sumOf { it.length + 1 }
        return text.replaceRange(base + from, base + to, replacement)
    }
}
