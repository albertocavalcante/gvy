// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

/**
 * A Groovy language level, as `major.minor`.
 *
 * Syntax is introduced at a minor release, never in a patch, so the patch part of a full version such as
 * `2.4.21` is not part of the level. Pre-release suffixes (`5.0.0-alpha-3`) are ignored for the same reason.
 */
data class GroovySyntaxVersion(val major: Int, val minor: Int) : Comparable<GroovySyntaxVersion> {
    init {
        require(major >= 0 && minor >= 0) { "Groovy version parts must not be negative: $major.$minor" }
    }

    override fun compareTo(other: GroovySyntaxVersion): Int =
        compareValuesBy(this, other, GroovySyntaxVersion::major, GroovySyntaxVersion::minor)

    override fun toString(): String = "$major.$minor"

    companion object {
        val V2_4: GroovySyntaxVersion = GroovySyntaxVersion(2, 4)
        val V3_0: GroovySyntaxVersion = GroovySyntaxVersion(3, 0)
        val V4_0: GroovySyntaxVersion = GroovySyntaxVersion(4, 0)
        val V5_0: GroovySyntaxVersion = GroovySyntaxVersion(5, 0)
        val V6_0: GroovySyntaxVersion = GroovySyntaxVersion(6, 0)

        private val VERSION = Regex("""^(\d+)(?:\.(\d+))?(?:\.\d+)*(?:[-+].*)?$""")

        /** Parses `4`, `2.4`, `2.4.21` or `5.0.0-alpha-3` to its `major.minor` level; a missing minor is 0. */
        fun parse(text: String): GroovySyntaxVersion = requireNotNull(parseOrNull(text)) {
            "Not a Groovy version: '$text'"
        }

        /** Like [parse], but returns `null` for text that is not a version. */
        fun parseOrNull(text: String): GroovySyntaxVersion? {
            val groups = VERSION.matchEntire(text.trim())?.groupValues
            val major = groups?.get(1)?.toIntOrNull()
            val minor = groups?.get(2)?.ifEmpty { "0" }?.toIntOrNull()
            return if (major != null && minor != null) GroovySyntaxVersion(major, minor) else null
        }
    }
}
