// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.eclipse.lsp4j.SemanticTokensLegend
import java.security.MessageDigest

internal fun highlightHash(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Client-owned identity. A semantic response has no authoritative document version of its own. */
internal class HighlightRequest(
    val uri: String,
    val generation: Int,
    val version: Int,
    val sourceHash: String,
)

/** One replay thread owns one URI. Requests are serial and intervening lifecycle events retire the active request. */
internal class HighlightTimeline(
    private val uri: String,
    negotiated: SemanticTokensLegend,
    private val encoding: String?,
) {
    private val legend = SemanticTokensLegend(negotiated.tokenTypes.toList(), negotiated.tokenModifiers.toList())
    private var generation = 0
    private var version = 0
    private var text: String? = null
    private var pending: HighlightRequest? = null

    init {
        require(encoding == null || encoding == "utf-16") { "Unsupported position encoding" }
        require(legend.tokenTypes.isNotEmpty() && legend.tokenModifiers.size <= 31) { "Unusable token legend" }
        for (names in listOf(legend.tokenTypes, legend.tokenModifiers)) {
            require(names.none { it.isBlank() } && names.distinct().size == names.size) { "Ambiguous legend" }
        }
    }

    fun open(source: String) {
        check(text == null)
        generation++
        version = 1
        text = source
    }

    fun change(source: String) {
        check(text != null)
        version++
        text = source
        pending = null
    }

    fun close() {
        check(text != null)
        pending = null
        text = null
    }

    fun issue(): HighlightRequest {
        check(pending == null)
        val hash = highlightHash(checkNotNull(text).toByteArray())
        return HighlightRequest(uri, generation, version, hash).also { pending = it }
    }

    fun cancel(request: HighlightRequest) {
        require(pending === request) { "Retired semantic request" }
        pending = null
    }

    fun answer(request: HighlightRequest, result: JsonElement): List<DecodedSemanticToken> {
        require(pending === request) { "Stale or foreign semantic response" }
        pending = null
        if (result == JsonNull) return emptyList()
        require(result is JsonObject && "edits" !in result) { "Expected a full token response" }
        val data = result["data"]
        require(data is JsonArray) { "Missing full token data" }
        val integers = data.map { value ->
            require(value is JsonPrimitive && !value.isString) { "Expected a token integer" }
            val integer = value.content.toIntOrNull()
            require(integer != null && integer.toString() == value.content) { "Invalid token integer" }
            integer
        }
        return SemanticTokenDecoder.decode(integers, legend, checkNotNull(text), encoding)
    }
}
