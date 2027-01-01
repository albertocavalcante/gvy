// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/**
 * Factory for creating test diagnostics.
 * Centralizes diagnostic creation to avoid duplication across test files.
 */
object TestDiagnosticFactory {
    private val DEFAULT_RANGE = Range(Position(0, 0), Position(0, 10))

    /**
     * Creates a CodeNarc diagnostic with sensible defaults.
     *
     * @param code The CodeNarc rule name
     * @param message The diagnostic message
     * @param line The line number (0-indexed)
     * @param startChar The starting character position
     * @param endChar The ending character position
     * @return A configured Diagnostic instance
     */
    fun createCodeNarcDiagnostic(
        code: String,
        message: String,
        line: Int = 0,
        startChar: Int = 0,
        endChar: Int = 10,
    ): Diagnostic = createDiagnostic(
        code = code,
        message = message,
        source = "CodeNarc",
        range = Range(Position(line, startChar), Position(line, endChar)),
    )

    /**
     * Creates a diagnostic with a custom source and optional range/severity.
     */
    fun createDiagnostic(
        code: String,
        message: String,
        source: String?,
        range: Range = DEFAULT_RANGE,
        severity: DiagnosticSeverity = DiagnosticSeverity.Warning,
    ): Diagnostic = Diagnostic().apply {
        this.range = range
        this.message = message
        this.source = source
        this.code = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(code)
        this.severity = severity
    }
}
