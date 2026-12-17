// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Base64

class HighlightWireTest {
    private val open = event("didOpen", """{"textDocument":{"uri":"file:///a","version":1,"text":"ab\n"}}""")
    private val change = edit()
    private val close = event("didClose", """{"textDocument":{"uri":"file:///a"}}""")
    private val request = event("semanticTokens/full", """{"textDocument":{"uri":"file:///a"}}""", """{"data":[]}""")

    @Test
    fun `binds changes and reopen generations to actual request IDs`() {
        val events = listOf(open, request, change, request, close, open, request, close)
        val result = HighlightWire.bind(snapshot(events), events)
        fun fields(key: String) = result.map { it.jsonObject.getValue(key).jsonPrimitive.content }
        assertThat(fields("generation")).containsExactly("1", "1", "2")
        assertThat(fields("clientVersion")).containsExactly("1", "2", "1")
        assertThat(fields("requestId")).containsExactly("1", "2", "3")
        assertThat(fields("sourceHash")).containsExactlyElementsOf(
            listOf("ab\n", "ac\n", "ab\n").map { highlightHash(it.toByteArray()) },
        )
    }

    @Test
    fun `rejects invalid lifecycle and source changes`() {
        fun reject(reason: String, vararg event: HighlightEvent) {
            val events = event.toList()
            rejects(snapshot(events), events, reason)
        }
        reject("Empty lifecycle trace")
        reject("closed document", request)
        reject("already open", open, open, request, close)
        reject("closed document", open, close, request)
        reject("remain open", open, request)
        reject("no requests", open, close)
        reject("version did not advance", open, edit(version = "1"), request, close)
        reject("canonical integer", open, edit(version = "1e0"), request, close)
        reject("outside source", open, edit(end = 9), request, close)
        val events = listOf(open, change, request, close)
        rejects(snapshot(listOf(open, request, close)), events, "frame count differs")
        rejects(snapshot(listOf(open, edit(end = 1), request, close)), events, "parameters differ")
    }

    @Test
    fun `binds full replacements and UTF-16 edits around an astral character`() {
        val unicode = event("didOpen", """{"textDocument":{"uri":"file:///a","version":1,"text":"a😀b\n"}}""")
        val replacement = event(
            "didChange",
            """{"textDocument":{"uri":"file:///a","version":3},"contentChanges":[{"text":"新\n"}]}""",
        )
        val events = listOf(unicode, edit(end = 3), request, replacement, request, close)
        val bindings = HighlightWire.bind(snapshot(events), events)
        assertThat(bindings.map { it.jsonObject.getValue("sourceHash").jsonPrimitive.content })
            .containsExactly(highlightHash("acb\n".toByteArray()), highlightHash("新\n".toByteArray()))
        val invalid = listOf(unicode, change, request, close)
        rejects(snapshot(invalid), invalid, "surrogate pair")
    }

    @Test
    fun `rejects missing duplicated reversed and failed responses and incomplete capture`() {
        val events = listOf(open, request, request, close)
        fun reject(reason: String, vararg responses: String) {
            rejects(snapshot(events, replies = responses.toList()), events, reason)
        }
        reject("duplicate response", reply(1), reply(1), reply(2))
        reject("Missing", reply(2))
        reject("out of request order", reply(2), reply(1))
        reject("Request failed", """{"jsonrpc":"2.0","id":1,"error":{}}""", reply(2))
        reject("result", reply(1).replace("[]", "[1]"), reply(2))
        reject("version", reply(1).replace("2.0", "1.0"), reply(2))
        rejects(snapshot(events, ids = listOf(1, 1)), events, "ID")
        rejects(snapshot(events, ids = listOf(null, 2)), events, "ID")
        rejects(snapshot(events, extra = """{"jsonrpc":"2.0","id":1,"method":"shutdown"}"""), events, "ID")
        rejects(snapshot(events, eof = false), events, "EOF")
        rejects(snapshot(events, gaps = setOf(WireEvidenceGap.BYTE_LIMIT)), events, "gaps")
    }

    private fun rejects(wire: WireEvidenceSnapshot, events: List<HighlightEvent>, reason: String) {
        assertThatThrownBy { HighlightWire.bind(wire, events) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining(reason)
    }

    private fun edit(version: String = "2", end: Int = 2) = event(
        "didChange",
        """{"textDocument":{"uri":"file:///a","version":$version},"contentChanges":[{"range":{
            "start":{"line":0,"character":1},"end":{"line":0,"character":$end}},"text":"c"}]}""",
    )

    private fun event(method: String, params: String, result: String? = null) = HighlightEvent(
        "textDocument/$method",
        Json.parseToJsonElement(params).jsonObject,
        result?.let { Json.parseToJsonElement(it) },
    )

    private fun reply(id: Int): String = """{"jsonrpc":"2.0","id":$id,"result":{"data":[]}}"""

    private fun snapshot(
        events: List<HighlightEvent>,
        ids: List<Int?> = (1..events.count { it.result != null }).toList(),
        replies: List<String> = ids.filterNotNull().map(::reply),
        extra: String? = null,
        eof: Boolean = true,
        gaps: Set<WireEvidenceGap> = emptySet(),
    ): WireEvidenceSnapshot {
        var next = 0
        val sent = events.map { event ->
            val id = if (event.result != null) ids[next++] else null
            val field = id?.let { ",\"id\":$it" }.orEmpty()
            """{"jsonrpc":"2.0","method":"${event.method}","params":${event.params}$field}"""
        }
        return WireEvidenceSnapshot(stream(replies, eof, gaps), stream(sent + listOfNotNull(extra), false))
    }

    private fun stream(
        messages: List<String>,
        eof: Boolean,
        gaps: Set<WireEvidenceGap> = emptySet(),
    ): WireStreamEvidence {
        val bytes = messages.joinToString("") { body ->
            "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
        }.toByteArray()
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return WireStreamEvidence(encoded, bytes.size, bytes.size.toLong(), eof, 0, gaps)
    }
}
