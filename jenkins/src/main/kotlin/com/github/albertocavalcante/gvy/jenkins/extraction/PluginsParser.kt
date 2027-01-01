// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.extraction

import com.github.albertocavalcante.gvy.jenkins.plugins.PluginsTxtLineParser
import java.nio.file.Path
import kotlin.io.path.readLines

/**
 * Represents a Jenkins plugin specification from plugins.txt.
 *
 * @property id The plugin ID (e.g., "workflow-basic-steps")
 * @property version The plugin version (e.g., "1058.v1" or "latest")
 */
data class PluginSpec(val id: String, val version: String) {
    /**
     * Returns a cache-friendly string representation.
     */
    fun toCacheKey(): String = "$id:$version"
}

/**
 * Parser for Jenkins plugins.txt files.
 *
 * The format is:
 * - One plugin per line: plugin-id:version
 * - Lines starting with # are comments
 * - Empty lines are ignored
 * - Inline comments are supported: plugin-id:version # comment
 *
 * This parser is deterministic - the same input always produces the same output
 * in the same order.
 */
object PluginsParser {

    /**
     * Parses a plugins.txt file and returns a list of plugin specifications.
     *
     * @param path Path to the plugins.txt file
     * @return List of PluginSpec in the order they appear in the file
     */
    fun parse(path: Path): List<PluginSpec> = path.readLines()
        .mapNotNull { line ->
            if (PluginsTxtLineParser.stripComment(line).isEmpty()) return@mapNotNull null
            parseLine(line)
        }

    private fun parseLine(line: String): PluginSpec {
        val entry = PluginsTxtLineParser.parseLine(line)
        require(entry != null && entry.version != null) {
            "Invalid plugin format: '$line'. Expected format: plugin-id:version"
        }

        validatePluginCoordinates(entry.name, entry.version)
        return PluginSpec(entry.name, entry.version)
    }
}

/** Both parser and downloader validate: callers can construct coordinates without parsing a plugins file. */
internal fun validatePluginCoordinates(pluginId: String, version: String) {
    require(isCoordinateSegment(pluginId)) { "Invalid Jenkins plugin ID" }
    require(isCoordinateSegment(version)) { "Invalid Jenkins plugin version" }
}

private val COORDINATE_SEGMENT = Regex("[A-Za-z0-9._-]+")

// A literal dot segment has special meaning in the download URL even if the cache filename is confined.
private fun isCoordinateSegment(value: String): Boolean =
    COORDINATE_SEGMENT.matches(value) && value != "." && value != ".."
