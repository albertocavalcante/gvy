// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxCheckResult
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFinding
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind
import com.github.albertocavalcante.groovyparser.syntax.NativeSyntaxVersionCheck
import com.github.albertocavalcante.groovyparser.syntax.VersionSyntaxChecker
import com.github.albertocavalcante.gvy.gls.version.CompilerMismatch
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetOrigin
import com.github.albertocavalcante.nativeapi.ParseResult
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.lang.ref.WeakReference

/** Code of a construct that the target Groovy version rejects (an error). */
const val VERSION_DIAGNOSTIC_CODE = "groovy-version"

/** Code of a construct that the target accepts but reads differently (a warning). */
const val VERSION_MEANING_DIAGNOSTIC_CODE = "groovy-version-meaning"
const val VERSION_DIAGNOSTIC_SOURCE = "gvy"

private const val PARSER_SOURCE = "groovy-parser"
private val NOT_SYNTAX_ERRORS = setOf("compilation-error", "project-transform-not-run")

/**
 * The constructs in [parseResult] that [target] rejects or reads differently, as LSP diagnostics; none without an
 * AST. [source] is the exact text that was parsed. Nothing is checked when no construct of the table can matter for
 * the target, so a Groovy 4 or later project pays nothing.
 */
internal fun versionDiagnostics(
    parseResult: ParseResult,
    source: String,
    target: TargetGroovyVersion,
): List<Diagnostic> {
    val module = parseResult.ast ?: return emptyList()
    if (GroovySyntaxFeatures.affectedBy(target.level).isEmpty()) return emptyList()
    return VersionSyntaxChecker.check(module, source, target.level)
        .filter { it.isReportable() }
        .map { it.toDiagnostic(target) }
}

/** A construct the target rejects, or one that it is recorded to read differently. */
internal fun VersionSyntaxFinding.isReportable(): Boolean =
    kind == VersionSyntaxFindingKind.UNSUPPORTED || GroovySyntaxFeatures.find(featureId)?.changesMeaning == true

/**
 * Remembers the findings of recent parses, so that mapping the same cached parse again (every diagnostics run
 * does) does not scan its tokens again. An entry holds its parse weakly, so it never keeps an AST alive, and is
 * valid only for the same target.
 */
internal class VersionFindingsCache(private val capacity: Int = DEFAULT_CAPACITY) {
    private class Entry(parse: ParseResult, val target: TargetGroovyVersion, val diagnostics: List<Diagnostic>) {
        val parse = WeakReference(parse)
    }

    private val entries = object : LinkedHashMap<Int, Entry>(capacity, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Entry>) = size > capacity
    }

    fun diagnosticsFor(parseResult: ParseResult, source: String, target: TargetGroovyVersion): List<Diagnostic> {
        val key = System.identityHashCode(parseResult)
        synchronized(entries) {
            entries[key]?.takeIf {
                it.parse.get() === parseResult && it.target == target
            }?.let { return it.diagnostics }
        }
        val computed = versionDiagnostics(parseResult, source, target)
        synchronized(entries) { entries[key] = Entry(parseResult, target, computed) }
        return computed
    }

    private companion object {
        const val DEFAULT_CAPACITY = 128
        const val LOAD_FACTOR = 0.75f
    }
}

internal fun VersionSyntaxFinding.toDiagnostic(target: TargetGroovyVersion): Diagnostic {
    val label = GroovySyntaxFeatures.find(featureId)?.label ?: featureId
    // Findings are 1-based and count UTF-16 units, like the editor's 0-based UTF-16 positions.
    val range = Range(Position(startLine - 1, startColumn - 1), Position(endLine - 1, endColumn - 1))
    return when (kind) {
        VersionSyntaxFindingKind.UNSUPPORTED -> Diagnostic(
            range,
            "Groovy $compilesSince or later is needed for $label; ${target.runsOn()}",
            DiagnosticSeverity.Error,
            VERSION_DIAGNOSTIC_SOURCE,
            VERSION_DIAGNOSTIC_CODE,
        )
        VersionSyntaxFindingKind.MEANING_DIFFERS -> Diagnostic(
            range,
            "On ${target.onGroovy()} this is read differently than on Groovy $meaningSince or later ($label). " +
                "General rule: ${meaningDiffersReason.orEmpty().trimEnd('.')}.",
            DiagnosticSeverity.Warning,
            VERSION_DIAGNOSTIC_SOURCE,
            VERSION_MEANING_DIAGNOSTIC_CODE,
        )
    }
}

/** The clause that names the target after the requirement: "Jenkins runs Groovy 2.4.21". */
private fun TargetGroovyVersion.runsOn() = when (origin) {
    TargetOrigin.JENKINS -> "Jenkins runs Groovy $display"
    TargetOrigin.OVERRIDE -> "this project targets Groovy $display (groovy.language.version)"
    TargetOrigin.DEPENDENCY -> "this project targets Groovy $display"
}

/** "Groovy 2.4.21", or "Groovy 2.4.21, which Jenkins runs," where Jenkins decided it. */
private fun TargetGroovyVersion.onGroovy() = when (origin) {
    TargetOrigin.JENKINS -> "Groovy $display, which Jenkins runs,"
    else -> "Groovy $display"
}

/**
 * Adds the caveat of [mismatch] to the errors that come from the host parser not reading [text]. Other diagnostics
 * are kept as they are, and no error is hidden.
 *
 * The compiler reports unresolved names and other later errors like syntax errors, so the parser alone is asked: a
 * source it reads has no syntax error. The exception is `val`, which Groovy 4 reads as the name of a missing class.
 */
internal fun List<Diagnostic>.annotatedForMismatch(mismatch: CompilerMismatch?, text: String): List<Diagnostic> {
    if (mismatch == null || none { it.isHostSyntaxError() }) return this
    val unreadable = NativeSyntaxVersionCheck()
        .check(text, "Script.groovy", mismatch.target.level) is GroovySyntaxCheckResult.NotParseable
    return map { diagnostic ->
        if (diagnostic.isHostSyntaxError() && (unreadable || diagnostic.isNewerKeyword(mismatch))) {
            Diagnostic(diagnostic.range, diagnostic.message + mismatch.syntaxErrorSuffix).apply {
                severity = diagnostic.severity
                source = diagnostic.source
                code = diagnostic.code
                tags = diagnostic.tags
                relatedInformation = diagnostic.relatedInformation
                data = diagnostic.data
            }
        } else {
            diagnostic
        }
    }
}

private fun Diagnostic.isNewerKeyword(mismatch: CompilerMismatch): Boolean =
    mismatch.target.version.major >= VAL_KEYWORD_MAJOR && message.startsWith("unable to resolve class val")

private const val VAL_KEYWORD_MAJOR = 6

private fun Diagnostic.isHostSyntaxError(): Boolean = severity == DiagnosticSeverity.Error &&
    source == PARSER_SOURCE &&
    code?.left !in NOT_SYNTAX_ERRORS
