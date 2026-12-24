// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFinding
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind
import com.github.albertocavalcante.groovyparser.syntax.VersionSyntaxChecker
import com.github.albertocavalcante.gvy.gls.version.CompilerMismatch
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetOrigin
import com.github.albertocavalcante.nativeapi.ParseResult
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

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
    return VersionSyntaxChecker.check(module, source, target.level).map { it.toDiagnostic(target) }
}

internal fun VersionSyntaxFinding.toDiagnostic(target: TargetGroovyVersion): Diagnostic {
    val label = GroovySyntaxFeatures.find(featureId)?.label ?: featureId
    val where = when (target.origin) {
        TargetOrigin.JENKINS -> "Jenkins runs Groovy ${target.display}"
        TargetOrigin.OVERRIDE -> "this project targets Groovy ${target.display} (groovy.language.version)"
        TargetOrigin.DEPENDENCY -> "this project targets Groovy ${target.display}"
    }
    // Findings are 1-based and count UTF-16 units, like the editor's 0-based UTF-16 positions.
    val range = Range(Position(startLine - 1, startColumn - 1), Position(endLine - 1, endColumn - 1))
    return when (kind) {
        VersionSyntaxFindingKind.UNSUPPORTED -> Diagnostic(
            range,
            "Groovy $compilesSince or later is needed for $label; $where",
            DiagnosticSeverity.Error,
            VERSION_DIAGNOSTIC_SOURCE,
            VERSION_DIAGNOSTIC_CODE,
        )
        VersionSyntaxFindingKind.MEANING_DIFFERS -> Diagnostic(
            range,
            "On Groovy ${target.display} this does not have its Groovy $meaningSince meaning ($label): " +
                "${meaningDiffersReason.orEmpty().trimEnd('.')}. $where",
            DiagnosticSeverity.Warning,
            VERSION_DIAGNOSTIC_SOURCE,
            VERSION_MEANING_DIAGNOSTIC_CODE,
        )
    }
}

/**
 * Adds the caveat of [mismatch] to the host parser's syntax errors. Other diagnostics are kept as they are, and no
 * error is hidden.
 */
internal fun List<Diagnostic>.annotatedForMismatch(mismatch: CompilerMismatch?): List<Diagnostic> {
    if (mismatch == null) return this
    return map { diagnostic ->
        if (diagnostic.isHostSyntaxError()) {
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

private fun Diagnostic.isHostSyntaxError(): Boolean = severity == DiagnosticSeverity.Error &&
    source == PARSER_SOURCE &&
    code?.left !in NOT_SYNTAX_ERRORS
