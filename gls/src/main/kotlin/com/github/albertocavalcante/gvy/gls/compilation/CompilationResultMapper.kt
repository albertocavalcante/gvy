// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxCheckResult
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersionCheck
import com.github.albertocavalcante.groovyparser.syntax.NativeSyntaxVersionCheck
import com.github.albertocavalcante.gvy.gls.version.CompilerMismatch
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseResult
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.Diagnostic
import java.util.concurrent.CancellationException

/**
 * Maps technical ParseResult into consumer-facing CompilationResult.
 * Handles diagnostic conversion, AST extraction, and result status determination.
 */
class CompilationResultMapper internal constructor(
    /** The parser alone, asked whether it reads a source that has errors; a test counts its runs. */
    private val syntaxCheck: GroovySyntaxVersionCheck = NativeSyntaxVersionCheck(),
    /** The target-version findings of one parse; a test passes a check that fails. */
    private val versionFindings: (ParseResult, String, TargetGroovyVersion) -> List<Diagnostic> = cachedFindings(),
) {
    constructor() : this(syntaxCheck = NativeSyntaxVersionCheck())

    private val unreadable = PerParseCache<Boolean>()

    private val logger = KotlinLogging.logger {}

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
        val parsed = parseResult.diagnostics.map { it.toLspDiagnostic() }
        val host = contained(parsed) {
            parsed.annotatedForMismatch(CompilerMismatch.of(target, loaded)) { isUnreadable(parseResult, content, it) }
        }
        val findings = target?.let { contained(emptyList()) { versionFindings(parseResult, content, it) } }.orEmpty()
        return host + listOfNotNull(parseResult.outcome.toDegradationDiagnostic()) + findings
    }

    /** A file the parser gave up on is not parsed again: a second parse of it is not safe. */
    private fun isUnreadable(parseResult: ParseResult, content: String, target: TargetGroovyVersion): Boolean =
        parseResult.outcome.fallback !in GAVE_UP && unreadable.get(parseResult, target) {
            syntaxCheck.check(content, "Script.groovy", target.level) is GroovySyntaxCheckResult.NotParseable
        }

    /**
     * The target-version additions are extras: when [step] fails, the parser's own result is kept and [fallback]
     * stands in. Other fatal errors are let through.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun contained(fallback: List<Diagnostic>, step: () -> List<Diagnostic>): List<Diagnostic> = try {
        step()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        skippedCheck(e, fallback)
    } catch (e: StackOverflowError) {
        skippedCheck(e, fallback)
    }

    private fun skippedCheck(failure: Throwable, fallback: List<Diagnostic>): List<Diagnostic> {
        logger.warn(failure) { "The target version check failed; keeping the parser's diagnostics" }
        return fallback
    }
}

private fun cachedFindings(): (ParseResult, String, TargetGroovyVersion) -> List<Diagnostic> {
    val findings = PerParseCache<List<Diagnostic>>()
    return { parse, source, target -> findings.get(parse, target) { versionDiagnostics(parse, source, target) } }
}

private val GAVE_UP = setOf(Fallback.TOO_DEEPLY_NESTED, Fallback.STACK_OVERFLOW)
