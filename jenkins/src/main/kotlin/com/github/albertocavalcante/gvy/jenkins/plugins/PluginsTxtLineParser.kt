// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.plugins

/**
 * Parsed entry from a single Jenkins `plugins.txt` line.
 *
 * Supported formats:
 * - `plugin-name`
 * - `plugin-name:version`
 * - `plugin-name:version:url`
 *
 * Inline `#` comments and surrounding whitespace are stripped before parsing.
 */
internal data class PluginsTxtEntry(val name: String, val version: String? = null, val url: String? = null)

/**
 * Shared line parser for Jenkins `plugins.txt` entries.
 */
internal object PluginsTxtLineParser {

    /**
     * Strips inline `#` comments and trims surrounding whitespace.
     */
    internal fun stripComment(line: String): String = line.substringBefore('#').trim()

    /**
     * Parses a single `plugins.txt` line into a [PluginsTxtEntry], or returns `null` for
     * blank lines, comment-only lines, or entries without a plugin name.
     */
    internal fun parseLine(line: String): PluginsTxtEntry? {
        val effective = stripComment(line)
        if (effective.isEmpty()) return null

        val parts = effective.split(':', limit = 3)
        val name = parts[0].trim()
        if (name.isEmpty()) return null

        val version = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        val url = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        return PluginsTxtEntry(name = name, version = version, url = url)
    }
}
