// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

internal fun highlightSample(first: List<DecodedSemanticToken>, settled: List<DecodedSemanticToken>): JsonObject =
    buildJsonObject {
        put("first", first.size)
        put("settled", settled.size)
        put("drift", first != settled)
    }

/** The edit removes only trim(). Coordinates before the deletion are identical in both sources. */
internal fun highlightDelta(
    original: List<DecodedSemanticToken>,
    partial: List<DecodedSemanticToken>,
    undo: List<DecodedSemanticToken>,
): JsonObject {
    val lost = original.filter { it.text != "trim" && it !in partial }
    return buildJsonObject {
        put("original", original.size)
        put("partial", partial.size)
        put("undo", undo.size)
        put("restored", original == undo)
        put("otherLosses", lost.size)
        put(
            "missing",
            buildJsonArray {
                for (token in lost) {
                    val role = when (token.type) {
                        "class", "keyword", "parameter", "method" -> token.type
                        else -> "other"
                    }
                    val start = token.range.start
                    add(JsonPrimitive("$role line ${start.line}:${start.character}"))
                }
            },
        )
    }
}

/** Opt-in local retention only. Never create raw files in the project or ordinary CI output directories. */
internal fun retainHighlight(root: Path, name: String, content: String) {
    require(name in setOf("original", "incomplete", "edits"))
    require(root.isAbsolute && root == root.toRealPath() && Files.isDirectory(root))
    require(Files.getFileStore(root).supportsFileAttributeView("posix")) { "Private capture needs POSIX permissions" }
    require(Files.getOwner(root) == Files.getOwner(Path.of(System.getProperty("user.home"))))
    require(Files.getPosixFilePermissions(root) == PosixFilePermissions.fromString("rwx------"))
    for (directory in generateSequence(root) { it.parent }) {
        require(Files.notExists(directory.resolve(".git"), LinkOption.NOFOLLOW_LINKS))
    }
    val options = setOf(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)
    val privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    Files.newByteChannel(root.resolve("$name.json"), options, privateMode).use { channel ->
        Channels.newWriter(channel, Charsets.UTF_8).use { it.write(content) }
    }
}
