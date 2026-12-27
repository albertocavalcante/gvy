// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import com.github.albertocavalcante.nativeapi.ParserSeverity
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticRelatedInformation
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

private val UNRESOLVED_TYPE =
    Regex("""unable to resolve class ([A-Za-z_$][A-Za-z0-9_$]*(?:\.[A-Za-z_$][A-Za-z0-9_$]*)*)""")

/** Preserve the compiler diagnostic and fix matchers. Link only a unique, fully qualified local declaration. */
internal fun ParseResult.toLspDiagnostics(): List<Diagnostic> {
    if (diagnostics.isEmpty() || outcome.excludedSources.isEmpty()) return diagnostics.map { it.toLspDiagnostic() }
    val excluded = outcome.excludedSources.filter { it.declaration != null }.groupBy { it.declaration?.qualifiedName }
    return diagnostics.map { parser ->
        val diagnostic = parser.toLspDiagnostic()
        if (excluded.isEmpty() || parser.severity != ParserSeverity.ERROR) return@map diagnostic
        val name = unresolvedType(parser.message)?.takeIf { '.' in it } ?: return@map diagnostic
        val failure = excluded[name]?.singleOrNull() ?: return@map diagnostic
        val declaration = failure.declaration ?: return@map diagnostic
        val missing = unresolvedType(failure.reason) ?: return@map diagnostic
        val point = Position(declaration.line, 0)
        val location = Location(declaration.uri, Range(point, point))
        val detail = "$name was excluded because $missing could not be resolved. Check the project classpath."
        diagnostic.relatedInformation = listOf(DiagnosticRelatedInformation(location, detail))
        diagnostic
    }
}

private fun unresolvedType(message: String): String? = message.takeIf { it.length < ParseOutcome.MAX_REASON_LENGTH }
    ?.let { UNRESOLVED_TYPE.matchEntire(it.trim())?.groupValues?.get(1) }

/**
 * Converts parser-level diagnostics into LSP diagnostics.
 */
fun ParserDiagnostic.toLspDiagnostic(): Diagnostic {
    val severity = when (this.severity) {
        ParserSeverity.ERROR -> DiagnosticSeverity.Error
        ParserSeverity.WARNING -> DiagnosticSeverity.Warning
        ParserSeverity.INFORMATION -> DiagnosticSeverity.Information
        ParserSeverity.HINT -> DiagnosticSeverity.Hint
    }
    val start = Position(range.start.line, range.start.character)
    val end = Position(range.end.line, range.end.character)
    return Diagnostic(Range(start, end), message, severity, source, code ?: "compiler")
}
