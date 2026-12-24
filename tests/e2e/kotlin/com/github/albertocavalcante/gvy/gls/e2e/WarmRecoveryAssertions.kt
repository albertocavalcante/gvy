// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertTrue

internal object WarmRecoveryAssertions {
    fun outline(result: JsonElement, fixture: ColdRecoveryFixture, name: String, previousNames: Set<String>) {
        if (result == JsonNull) {
            ColdRecoveryAssertions.outline(result, fixture, name)
            return
        }
        val pending = ArrayDeque<JsonElement>()
        pending.addAll(result.jsonArray)
        val staleNames = mutableSetOf<String>()
        val lines = fixture.text.lineSequence().toList()
        while (pending.isNotEmpty()) {
            val symbol = pending.removeLast() as? JsonObject
            requireNotNull(symbol) { "Invalid outline symbol" }
            val symbolName = symbol["name"] as? JsonPrimitive
            require(symbolName != null && symbolName.isString) { "Invalid outline symbol name" }
            require(integer(symbol["kind"]) in 1..26) { "Invalid outline symbol kind" }
            val range = span(symbol["range"], lines)
            val selection = span(symbol["selectionRange"], lines)
            require(selection.first >= range.first && selection.second <= range.second) {
                "Outline selection is outside its range"
            }
            if (symbolName.content in previousNames) staleNames.add(symbolName.content)
            val children = symbol["children"]
            if (children != null && children != JsonNull) {
                require(children is JsonArray) { "Invalid outline symbol children" }
                pending.addAll(children)
            }
        }
        assertTrue(staleNames.isEmpty(), "Stale warm outline symbols: $staleNames")
        ColdRecoveryAssertions.outline(result, fixture, name)
    }

    private fun integer(value: JsonElement?): Int {
        val number = value as? JsonPrimitive
        require(number != null && !number.isString && number.content.matches(Regex("0|[1-9][0-9]*"))) {
            "Invalid outline integer"
        }
        return requireNotNull(number.content.toIntOrNull()) { "Outline integer is too large" }
    }

    private data class Position(val line: Int, val character: Int) : Comparable<Position> {
        override fun compareTo(other: Position): Int = compareValuesBy(this, other, Position::line, Position::character)
    }

    private fun span(value: JsonElement?, lines: List<String>): Pair<Position, Position> {
        val range = value as? JsonObject
        requireNotNull(range) { "Invalid outline range" }
        fun position(key: String): Position {
            val position = range[key] as? JsonObject
            requireNotNull(position) { "Invalid outline position" }
            val line = integer(position["line"])
            val character = integer(position["character"])
            require(line in lines.indices && character <= lines[line].length) { "Outline position is outside source" }
            return Position(line, character)
        }
        val start = position("start")
        val end = position("end")
        require(start <= end) { "Reversed outline range" }
        return start to end
    }

    fun completion(result: JsonElement, marker: String, previousMarkers: Set<String>, prefix: Boolean) {
        if (result == JsonNull) throw AssertionError("recovery: missing warm enum completion $marker")
        val items = if (result is JsonArray) result else result.jsonObject.getValue("items").jsonArray
        val labels = items.map { it.jsonObject.getValue("label").jsonPrimitive.content }.toSet()
        val expected = if (prefix) {
            setOf("NEW", marker)
        } else {
            setOf("NEW", "PAID", "SHIPPED", "CANCELLED", marker)
        }
        assertTrue(labels.containsAll(expected), "Missing current enum members: ${expected - labels}")
        assertTrue(labels.intersect(previousMarkers).isEmpty(), "Stale warm enum marker")
    }
}
