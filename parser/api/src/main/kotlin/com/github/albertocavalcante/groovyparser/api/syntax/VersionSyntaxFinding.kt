// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

/**
 * A construct that a target Groovy version does not accept, found in source that parsed as a newer version.
 *
 * Coordinates follow [com.github.albertocavalcante.groovyparser.api.model.Position] and Groovy's own node numbering,
 * not the 0-based editor positions of the native parser's diagnostics:
 *
 * - lines and columns are 1-based;
 * - columns count UTF-16 code units, like Kotlin and Java string indexes, not code points;
 * - the start is inclusive and the end is exclusive, so a one-token finding at the start of a file is
 *   `1:1` to `1:(length + 1)`.
 *
 * Convert at the edge to 0-based positions (subtract 1 from line and column) when handing it to an editor.
 *
 * @property featureId Id of the [GroovySyntaxFeature] that was used.
 * @property since First language level that accepts the construct.
 */
data class VersionSyntaxFinding(
    val featureId: String,
    val since: GroovySyntaxVersion,
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
)
