// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jupyter.core.zmq

import com.github.albertocavalcante.gvy.jupyter.core.protocol.Header
import com.github.albertocavalcante.gvy.jupyter.core.protocol.JupyterMessage
import com.github.albertocavalcante.gvy.jupyter.core.protocol.byteArrayListHashCode
import com.github.albertocavalcante.gvy.jupyter.core.protocol.byteArrayListsEqual
import com.github.albertocavalcante.gvy.jupyter.core.security.HmacSigner
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Represents a Jupyter message in wire protocol format.
 *
 * Jupyter messages are sent as multipart ZMQ messages with structure:
 * ```
 * [identity frames...]  ← Router socket identities
 * b'<IDS|MSG>'          ← Delimiter
 * b'signature'          ← HMAC-SHA256 signature (hex)
 * b'header'             ← JSON
 * b'parent_header'      ← JSON
 * b'metadata'           ← JSON
 * b'content'            ← JSON
 * [extra buffers...]    ← Optional binary buffers
 * ```
 *
 * @see <a href="https://jupyter-client.readthedocs.io/en/stable/messaging.html#the-wire-protocol">
 *     Jupyter Wire Protocol</a>
 */
data class WireMessage(
    val identities: List<ByteArray>,
    val signature: String,
    val header: String,
    val parentHeader: String,
    val metadata: String,
    val content: String,
    val buffers: List<ByteArray> = emptyList(),
    /** Exact received bytes of header, parent_header, metadata, content; set by [fromFrames]. */
    private val rawSignedParts: List<ByteArray>? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WireMessage) return false
        return signature == other.signature &&
            header == other.header &&
            parentHeader == other.parentHeader &&
            metadata == other.metadata &&
            content == other.content &&
            byteArrayListsEqual(identities, other.identities) &&
            byteArrayListsEqual(buffers, other.buffers) &&
            byteArrayListsEqual(rawSignedParts, other.rawSignedParts)
    }

    override fun hashCode(): Int {
        var result = byteArrayListHashCode(identities)
        result = HASH_MULTIPLIER * result + signature.hashCode()
        result = HASH_MULTIPLIER * result + header.hashCode()
        result = HASH_MULTIPLIER * result + parentHeader.hashCode()
        result = HASH_MULTIPLIER * result + metadata.hashCode()
        result = HASH_MULTIPLIER * result + content.hashCode()
        result = HASH_MULTIPLIER * result + byteArrayListHashCode(buffers)
        result = HASH_MULTIPLIER * result + byteArrayListHashCode(rawSignedParts)
        return result
    }

    /**
     * Convert to ZMQ multipart frames (without recomputing signature).
     */
    fun toFrames(): List<ByteArray> = buildList {
        addAll(identities)
        add(DELIMITER_BYTES)
        add(signature.toByteArray(Charsets.UTF_8))
        add(header.toByteArray(Charsets.UTF_8))
        add(parentHeader.toByteArray(Charsets.UTF_8))
        add(metadata.toByteArray(Charsets.UTF_8))
        add(content.toByteArray(Charsets.UTF_8))
        addAll(buffers)
    }

    /**
     * Convert to ZMQ multipart frames with computed signature.
     */
    fun toSignedFrames(signer: HmacSigner): List<ByteArray> {
        val parts = listOf(header, parentHeader, metadata, content)
        val computedSignature = signer.sign(parts)
        return this.copy(signature = computedSignature).toFrames()
    }

    /**
     * Check the HMAC signature over header, parent_header, metadata and content (in that order).
     *
     * Always true when the signer has no key (signing disabled by the connection file).
     */
    fun hasValidSignature(signer: HmacSigner): Boolean {
        if (!signer.isEnabled) return true
        val raw = rawSignedParts
            ?: listOf(header, parentHeader, metadata, content).map { it.toByteArray(Charsets.UTF_8) }
        return signer.verifyBytes(signature, raw)
    }

    /**
     * Convert this wire message to a high-level JupyterMessage.
     *
     * Parses JSON fields into structured data.
     */
    fun toJupyterMessage(): JupyterMessage {
        val parsedHeader = parseHeader(header)
        val parsedParentHeader = if (parentHeader.isBlank() || parentHeader == "{}") {
            null
        } else {
            parseHeader(parentHeader)
        }
        val parsedMetadata = parseJsonObject(metadata)
        val parsedContent = parseJsonObject(content)

        return JupyterMessage(
            header = parsedHeader,
            parentHeader = parsedParentHeader,
            metadata = parsedMetadata,
            content = parsedContent,
            identities = identities.toMutableList(),
        )
    }

    private fun parseHeader(json: String): Header {
        if (json.isBlank() || json == "{}") {
            return Header()
        }
        return runCatching {
            jsonParser.decodeFromString<Header>(json)
        }.onFailure { throwable ->
            logger.debug(throwable) { "Failed to parse Jupyter header JSON" }
        }.getOrElse {
            Header()
        }
    }

    private fun parseJsonObject(json: String): Map<String, Any> {
        if (json.isBlank() || json == "{}") {
            return emptyMap()
        }
        return runCatching {
            val element = jsonParser.parseToJsonElement(json)
            (element as? JsonObject)?.let { jsonObjectToMap(it) } ?: emptyMap()
        }.onFailure { throwable ->
            logger.debug(throwable) { "Failed to parse Jupyter JSON object" }
        }.getOrElse {
            emptyMap()
        }
    }

    private fun jsonObjectToMap(element: JsonObject, depth: Int = 0): Map<String, Any> {
        require(depth < MAX_JSON_DEPTH) { "Jupyter JSON nesting exceeds maximum depth $MAX_JSON_DEPTH" }
        return element.entries
            .mapNotNull { (k, v) -> jsonElementToValue(v, depth + 1)?.let { value -> k to value } }
            .toMap()
    }

    private fun jsonArrayToList(element: JsonArray, depth: Int): List<Any> {
        require(depth < MAX_JSON_DEPTH) { "Jupyter JSON nesting exceeds maximum depth $MAX_JSON_DEPTH" }
        return element.mapNotNull { jsonElementToValue(it, depth + 1) }
    }

    private fun jsonElementToValue(element: JsonElement, depth: Int): Any? = when (element) {
        is JsonNull -> null
        is JsonPrimitive -> parsePrimitive(element)
        is JsonObject -> jsonObjectToMap(element, depth)
        is JsonArray -> jsonArrayToList(element, depth)
    }

    private fun parsePrimitive(element: JsonPrimitive): Any {
        // If it's a quoted string in JSON, keep it as a string
        if (element.isString) {
            return element.content
        }
        // For non-string primitives, use kotlinx.serialization helpers
        // Order matters: boolean first, then long, then double, finally fall back to string
        return element.booleanOrNull
            ?: element.longOrNull
            ?: element.doubleOrNull
            ?: element.content
    }

    companion object {
        private val logger = KotlinLogging.logger {}
        private val jsonParser = Json { ignoreUnknownKeys = true }
        const val DELIMITER = "<IDS|MSG>"
        private val DELIMITER_BYTES = DELIMITER.toByteArray(Charsets.UTF_8)

        /**
         * Number of required frames after delimiter:
         * signature, header, parent_header, metadata, content
         */
        private const val REQUIRED_FRAMES_AFTER_DELIMITER = 5

        // Frame indices after delimiter
        private const val IDX_SIGNATURE = 0
        private const val IDX_HEADER = 1
        private const val IDX_PARENT_HEADER = 2
        private const val IDX_METADATA = 3
        private const val IDX_CONTENT = 4

        /**
         * Parse ZMQ multipart frames into a WireMessage.
         *
         * @param frames List of byte arrays from ZMQ recv
         * @return Parsed WireMessage
         * @throws IllegalArgumentException if frames are malformed
         */
        fun fromFrames(frames: List<ByteArray>): WireMessage {
            // Find delimiter index
            val delimiterIndex = frames.indexOfFirst { it.contentEquals(DELIMITER_BYTES) }
            require(delimiterIndex >= 0) {
                "Invalid wire message: missing delimiter '$DELIMITER'"
            }

            val framesAfterDelimiter = frames.size - delimiterIndex - 1
            require(framesAfterDelimiter >= REQUIRED_FRAMES_AFTER_DELIMITER) {
                "Invalid wire message: need $REQUIRED_FRAMES_AFTER_DELIMITER frames " +
                    "after delimiter, got $framesAfterDelimiter"
            }

            // Extract parts
            val identities = frames.subList(0, delimiterIndex).toList()
            val afterDelimiter = frames.subList(delimiterIndex + 1, frames.size)

            val signature = String(afterDelimiter[IDX_SIGNATURE], Charsets.UTF_8)
            val header = String(afterDelimiter[IDX_HEADER], Charsets.UTF_8)
            val parentHeader = String(afterDelimiter[IDX_PARENT_HEADER], Charsets.UTF_8)
            val metadata = String(afterDelimiter[IDX_METADATA], Charsets.UTF_8)
            val content = String(afterDelimiter[IDX_CONTENT], Charsets.UTF_8)

            // Any remaining frames are buffers
            val buffers = if (afterDelimiter.size > REQUIRED_FRAMES_AFTER_DELIMITER) {
                afterDelimiter.subList(REQUIRED_FRAMES_AFTER_DELIMITER, afterDelimiter.size).toList()
            } else {
                emptyList()
            }

            return WireMessage(
                identities = identities,
                signature = signature,
                header = header,
                parentHeader = parentHeader,
                metadata = metadata,
                content = content,
                buffers = buffers,
                rawSignedParts = afterDelimiter.subList(IDX_HEADER, IDX_CONTENT + 1).toList(),
            )
        }

        private const val HASH_MULTIPLIER = 31
        private const val MAX_JSON_DEPTH = 128
    }
}
