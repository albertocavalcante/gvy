// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

/**
 * Checks Groovy source against a target language level without exposing a compiler type.
 *
 * A parser that wants to honour a configured language level asks for an implementation with
 * [GroovySyntaxVersionChecks.default] instead of depending on the module that reads the syntax tree. An
 * implementation registers itself in `META-INF/services/` under this interface's name.
 */
fun interface GroovySyntaxVersionCheck {
    /**
     * Reports each construct in [source] that [target] rejects or reads differently.
     *
     * @param sourceName Name used in the source unit, for example the file name.
     */
    fun check(source: String, sourceName: String, target: GroovySyntaxVersion): GroovySyntaxCheckResult
}

/** The outcome of a [GroovySyntaxVersionCheck]. */
sealed interface GroovySyntaxCheckResult {
    /** The source was read; [findings] are in source order and empty when the target accepts everything. */
    data class Checked(val findings: List<VersionSyntaxFinding>) : GroovySyntaxCheckResult

    /**
     * The source could not be read as Groovy, so nothing was checked. [line] and [column] are 1-based when the reader
     * reported a position.
     */
    data class NotParseable(val reason: String, val line: Int? = null, val column: Int? = null) :
        GroovySyntaxCheckResult
}
