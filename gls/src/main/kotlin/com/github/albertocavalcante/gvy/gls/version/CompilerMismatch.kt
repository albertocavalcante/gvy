// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.version

import groovy.lang.GroovySystem

/**
 * A target whose Groovy line (`major.minor`) differs from that of the compiler gvy loaded, which then parses the
 * target's files with another version's grammar. [loaded] is read at run time, never assumed.
 */
data class CompilerMismatch(val target: TargetGroovyVersion, val loaded: GroovyVersion) {
    /** One sentence for the Problems view's caveat on a syntax error: annotates it, never replaces it. */
    val syntaxErrorSuffix: String
        get() = " (gvy parsed this with Groovy ${loaded.raw}; the target is Groovy ${target.display})"

    /** The one-time notice for the target's context. */
    val notice: String
        get() {
            val subject =
                if (target.jenkinsFile) "Jenkins pipeline and shared-library files" else "This project's files"
            val source =
                if (target.origin ==
                    TargetOrigin.JENKINS
                ) {
                    ", which Jenkins runs,"
                } else {
                    " (from ${target.origin.label}),"
                }
            return "$subject target Groovy ${target.display}$source but gvy analyses them with Groovy " +
                "${loaded.raw}. Syntax errors and types may differ from what Groovy ${target.display} reports."
        }

    companion object {
        /** The version of the compiler loaded into this process. */
        fun loadedCompiler(): GroovyVersion? = GroovyVersion.parse(GroovySystem.getVersion())

        /** The mismatch for [target] against [loaded], or null when the lines match or either is unknown. */
        fun of(target: TargetGroovyVersion?, loaded: GroovyVersion? = loadedCompiler()): CompilerMismatch? {
            if (target == null || loaded == null) return null
            val same = target.version.major == loaded.major && target.version.minor == loaded.minor
            return if (same) null else CompilerMismatch(target, loaded)
        }
    }
}
