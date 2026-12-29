// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserSeverity

/**
 * Why a later-phase compile of the linted file gave no AST, with the rules that asked for it ([rules]) and so skipped
 * the file (#2749). [line] and [character] are zero-based and null when the compiler gave no position.
 */
internal data class CompileFailure(
    val reason: String,
    val line: Int?,
    val character: Int?,
    val rules: List<String> = emptyList(),
) {
    companion object {
        private const val MAX_REASON_LENGTH = 200
        private const val GENERIC_REASON = "the compile was degraded"
        private val COMPILER_LINE_PREFIX = Regex("^[^:]*: \\d+: ")

        /** The first compile error of [result], else the reason the parser gave up types; never invented. */
        fun of(result: ParseResult): CompileFailure {
            val error = result.diagnostics.firstOrNull { it.severity == ParserSeverity.ERROR }
            val text = error?.message ?: result.outcome.fallbackReason
                ?: result.outcome.excludedSources.firstOrNull()?.reason
            val position = error?.range?.start
            return CompileFailure(
                reason = text?.let(::firstError) ?: GENERIC_REASON,
                line = position?.line,
                character = position?.character,
            )
        }

        /** The first informative line: Groovy prefixes errors with `startup failed:` and a `file: N:` marker. */
        private fun firstError(message: String): String = message.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("startup failed") && !it.startsWith("@ line") }
            ?.replace(COMPILER_LINE_PREFIX, "")
            ?.take(MAX_REASON_LENGTH)
            ?: GENERIC_REASON
    }
}

/**
 * Rules that skipped the whole file because it does not compile for analysis: a pure value computed in the analysis
 * layer, turned into a diagnostic by the provider. [ruleNames] is sorted and unique; the report exists only when at
 * least one active rule asked for an AST it did not get.
 */
data class SkippedRulesReport(
    val ruleNames: List<String>,
    val reason: String,
    /** Zero-based position of the first compile error, or null when unknown. */
    val line: Int? = null,
    val character: Int? = null,
) {
    companion object {
        const val CODE = "CodeNarcRulesSkipped"
        private const val MAX_LISTED = 5
        private val UNRESOLVED_CLASS = Regex("""^unable to resolve class ([\w.$]+)""")

        /** The report of the failures of one analysis, or null when no rule was skipped. The first failure leads. */
        internal fun of(failures: List<CompileFailure>): SkippedRulesReport? {
            val first = failures.firstOrNull() ?: return null
            val names = failures.flatMap { it.rules }.distinct().sorted()
            return if (names.isEmpty()) null else SkippedRulesReport(names, first.reason, first.line, first.character)
        }
    }

    /**
     * One sentence for a human or an agent; says only what is known. An unresolved class is a limit of gvy's analysis
     * (a shared-library or plugin class it cannot see), not a fault of the file, so it is worded as one (#2776).
     */
    fun message(): String {
        val count = ruleNames.size
        val listed = ruleNames.take(MAX_LISTED).joinToString() +
            if (count > MAX_LISTED) " and ${count - MAX_LISTED} more" else ""
        val noun = if (count == 1) "rule" else "rules"
        val cause = unresolvedClass()?.let {
            "gvy's analysis cannot see class $it (for example a shared-library or plugin class); " +
                "the file itself may be fine"
        } ?: "the file does not compile for analysis ($reason)"
        return "$count CodeNarc $noun skipped: $cause. Skipped: $listed."
    }

    /** The class of an `unable to resolve class X` error (a trailing ` for annotation` is ignored), else null. */
    private fun unresolvedClass(): String? = UNRESOLVED_CLASS.find(reason)?.groupValues?.get(1)
}

/** The results of one analysis, with the skip report when rules could not run. */
data class AnalysisOutcome(val results: org.codenarc.results.Results, val skippedRules: SkippedRulesReport?)

/**
 * A [CodeAnalyzer] that also reports the rules it had to skip. A decorator or wrapper around one must forward
 * [analyzeWithReport]: if it only forwards [analyze], the provider falls back to it and the hint is silently lost.
 */
interface ReportingCodeAnalyzer : CodeAnalyzer {
    /** As [analyze]; [compileProfile] sets up the compile of the rules that need an AST past the default phase. */
    fun analyzeWithReport(
        sourceCode: String,
        fileName: String,
        rulesetContent: String,
        propertiesFile: String? = null,
        compileProfile: AnalysisCompileProfile = AnalysisCompileProfile.PlainGroovy,
    ): AnalysisOutcome
}
