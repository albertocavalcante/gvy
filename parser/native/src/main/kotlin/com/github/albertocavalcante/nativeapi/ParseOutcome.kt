// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.nativeapi

import org.codehaus.groovy.control.Phases

/** Why a parse had to settle for an earlier compile phase than the one requested. */
enum class Fallback {
    /** The compilation failed, so the parser retried at [Phases.CONVERSION]. */
    COMPILATION_FAILED,

    /** A class degraded into a script (typically an unresolved superclass), so the parser retried at CONVERSION. */
    SCRIPT_FALLBACK,

    /** The source nests deeper than [ParseRequest.maxNesting]; it was not compiled, so there is no AST. */
    TOO_DEEPLY_NESTED,

    /** The compiler overflowed its stack on this source (within the limit): the compile was abandoned, no AST. */
    STACK_OVERFLOW,
}

/** Stable [ParserDiagnostic.code] of the error reported for a source that nests too deeply to compile. */
const val TOO_DEEPLY_NESTED_CODE = "too-deeply-nested"

/** A source left out of a compile because it fails to compile; [source] is a URI or path, [reason] its first error. */
data class ExcludedSource(
    val source: String,
    val reason: String,
    /** True when it was left out for nesting too deeply to compile (or overflowing the compiler), not for an error. */
    val tooDeeplyNested: Boolean = false,
    /**
     * True for a source that was not at fault: the compiler overflowed its stack on a unit that held it, so the file
     * was compiled alone to find out whether the overflow was its own.
     */
    val isolatedAfterOverflow: Boolean = false,
    /** Detached location of one unambiguous declaration from the failed disk source. */
    val declaration: ExcludedDeclaration? = null,
)

/** Only file URIs captured from workspace inputs. Lines use the same zero-based convention as parser diagnostics. */
data class ExcludedDeclaration(
    val qualifiedName: String,
    val uri: String,
    val line: Int,
    /** Same-package constructor expressions in the requested source, before the exclusion retry. */
    val constructorUses: Set<ParserRange> = emptySet(),
)

/**
 * How a parse got to its [ParseResult]: whether the requested phase was reached and what was set
 * aside on the way. The default is the undegraded outcome.
 */
data class ParseOutcome(
    val requestedPhase: Int = Phases.CANONICALIZATION,
    val achievedPhase: Int = requestedPhase,
    val excludedSources: List<ExcludedSource> = emptyList(),
    val fallback: Fallback? = null,
    /** The error that triggered [fallback], truncated. */
    val fallbackReason: String? = null,
    /** Fully qualified names of the classes that could not be resolved and were compiled as empty stubs. */
    val stubbedClasses: List<String> = emptyList(),
    /**
     * Classes the workspace class locator did not look up because the compile had already added its cap of
     * located files (#1425): a long hierarchy chain is cut there and the rest stays unresolved.
     */
    val unlocatedClasses: List<String> = emptyList(),
) {
    /** True when the result lacks the type resolution that was asked for. */
    val typesUnresolved: Boolean get() = achievedPhase < requestedPhase

    /** True when anything was given up to produce the result. */
    val isDegraded: Boolean get() = typesUnresolved || fallback != null || excludedSources.isNotEmpty() ||
        stubbedClasses.isNotEmpty() || unlocatedClasses.isNotEmpty()

    companion object {
        const val MAX_REASON_LENGTH = 200

        fun truncate(message: String): String = message.trim().lineSequence().first().take(MAX_REASON_LENGTH)
    }
}
