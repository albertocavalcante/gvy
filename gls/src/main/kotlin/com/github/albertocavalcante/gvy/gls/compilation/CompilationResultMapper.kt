// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.version.CompilerMismatch
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.nativeapi.ParseResult
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.Diagnostic

/**
 * Maps technical ParseResult into consumer-facing CompilationResult.
 * Handles diagnostic conversion, AST extraction, and result status determination.
 */
class CompilationResultMapper {
    private val logger = KotlinLogging.logger {}
    private val findingsCache = VersionFindingsCache()

    /**
     * Maps a ParseResult into a CompilationResult.
     *
     * @param target The Groovy version the file is meant to run on, or null when it is unknown. When known, the
     *   result also carries the constructs that version rejects, and syntax errors carry the caveat that another
     *   compiler parsed the file.
     * @param loaded The compiler loaded into this process.
     */
    fun map(
        parseResult: ParseResult,
        content: String,
        target: TargetGroovyVersion? = null,
        loaded: GroovyVersion? = CompilerMismatch.loadedCompiler(),
    ): CompilationResult {
        val diagnostics = diagnosticsOf(parseResult, content, target, loaded)
        val ast = parseResult.ast

        return if (ast != null) {
            val isSuccess = parseResult.isSuccessful
            CompilationResult(
                isSuccess,
                ast,
                diagnostics,
                content,
                parseCompleted = true,
                sourceAnnotations = parseResult.sourceAnnotations,
                astModel = parseResult.astModel,
                outcome = parseResult.outcome,
            )
        } else {
            logger.debug { "Parse result has no AST, returning failure result" }
            CompilationResult(
                false,
                null,
                diagnostics,
                content,
                parseCompleted = true,
                sourceAnnotations = parseResult.sourceAnnotations,
                astModel = parseResult.astModel,
                outcome = parseResult.outcome,
            )
        }
    }

    /**
     * Maps a cached ParseResult into a CompilationResult.
     */
    fun mapFromCache(
        parseResult: ParseResult,
        content: String,
        target: TargetGroovyVersion? = null,
        loaded: GroovyVersion? = CompilerMismatch.loadedCompiler(),
    ): CompilationResult? {
        val ast = parseResult.ast ?: return null
        val diagnostics = diagnosticsOf(parseResult, content, target, loaded)
        return CompilationResult(
            parseResult.isSuccessful,
            ast,
            diagnostics,
            content,
            parseCompleted = true,
            sourceAnnotations = parseResult.sourceAnnotations,
            astModel = parseResult.astModel,
            outcome = parseResult.outcome,
        )
    }

    /**
     * The parser's diagnostics, plus the notice that types are unresolved when the parse degraded, plus the
     * constructs the [target] rejects. Computed from the parse each time, so a cached result never reports twice.
     */
    private fun diagnosticsOf(
        parseResult: ParseResult,
        content: String,
        target: TargetGroovyVersion?,
        loaded: GroovyVersion?,
    ): List<Diagnostic> {
        val host = parseResult.diagnostics.map { it.toLspDiagnostic() }
            .annotatedForMismatch(CompilerMismatch.of(target, loaded))
        val findings = target?.let { findingsCache.diagnosticsFor(parseResult, content, it) }.orEmpty()
        return host + listOfNotNull(parseResult.outcome.toDegradationDiagnostic()) + findings
    }
}
