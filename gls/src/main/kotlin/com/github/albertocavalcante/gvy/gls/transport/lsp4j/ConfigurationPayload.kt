// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.transport.lsp4j

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import com.google.gson.JsonObject as LspJsonObject

/** Converts protocol settings into values understood by the existing configuration parser. */
internal fun configurationPayload(payload: Any?): Map<String, Any>? =
    configurationPatch(payload)?.mapNotNull { (key, value) -> value?.let { key to it } }?.toMap()

/** A live settings patch retains explicit nulls so a client can reset individual settings. */
internal fun configurationPatch(payload: Any?): Map<String, Any?>? = when (payload) {
    is JsonObject -> payload.toConfigurationPatch()
    is Map<*, *> -> payload.entries.mapNotNull { (key, value) ->
        if (key is String) key to value else null
    }.toMap()
    is LspJsonObject -> parseLspConfiguration(payload)
    else -> null
}

// TODO(#1704): Remove the LSP4J adapter when the protocol transport migrates to LSP4K.
//   See: https://github.com/albertocavalcante/gvy/issues/1704
private fun parseLspConfiguration(payload: LspJsonObject): Map<String, Any?>? = try {
    (Json.parseToJsonElement(payload.toString()) as? JsonObject)?.toConfigurationPatch()
} catch (_: IllegalArgumentException) {
    null
}

private fun JsonObject.toConfigurationPatch(): Map<String, Any?> =
    entries.associate { (key, value) -> key to value.toConfigurationValue() }

private fun JsonElement.toConfigurationValue(): Any? = when (this) {
    JsonNull -> null
    is JsonObject -> entries.associate { (key, value) -> key to value.toConfigurationValue() }
    is JsonArray -> map { it.toConfigurationValue() }
    is JsonPrimitive -> when {
        isString -> content
        booleanOrNull != null -> booleanOrNull
        else -> doubleOrNull
    }
}
