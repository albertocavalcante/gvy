// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.internal.ParserDiagnosticConverter
import com.github.albertocavalcante.groovyparser.internal.SourceSnapshot
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.common.ast.isStubSourceName
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import com.github.albertocavalcante.nativeapi.ParserRange
import com.github.albertocavalcante.nativeapi.ParserSeverity
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.CompilationFailedException
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.messages.ExceptionMessage
import org.codehaus.groovy.control.messages.LocatedMessage
import org.codehaus.groovy.control.messages.Message
import org.codehaus.groovy.control.messages.SimpleMessage
import org.codehaus.groovy.control.messages.SyntaxErrorMessage

internal const val COMPILATION_FAILED_MESSAGE_PREFIX = "Compilation failed:"
private val compileLogger = KotlinLogging.logger {}

/** A useful raw cause, before source-location filtering discards unit-wide errors. */
internal fun firstCompilerCause(messages: List<Message>): String? = messages.asSequence().mapNotNull { message ->
    val text = when (message) {
        is SyntaxErrorMessage -> {
            val cause = message.cause
            val detail = cause.originalMessage?.let(::firstMeaningfulLine)
            detail?.let { listOfNotNull(cause.sourceLocator?.substringAfterLast('/'), it).joinToString(": ") }
        }
        is LocatedMessage -> message.message
        is SimpleMessage -> message.message
        is ExceptionMessage -> message.cause?.message
        // Unknown compiler messages may execute arbitrary write() logic; never render them for fallback text.
        else -> null
    }
    text?.let(::firstMeaningfulLine)?.let(ParseOutcome::truncate)
}.firstOrNull()

private fun firstMeaningfulLine(text: String): String? = text.lineSequence()
    .map { it.trim() }
    .firstOrNull { it.isNotBlank() && !isCompilerBoilerplate(it) }

private fun isCompilerBoilerplate(text: String): Boolean {
    val trimmed = text.trim()
    val withoutPrefix = if (trimmed.startsWith(COMPILATION_FAILED_MESSAGE_PREFIX, ignoreCase = true)) {
        trimmed.substring(COMPILATION_FAILED_MESSAGE_PREFIX.length)
    } else {
        trimmed
    }
    val stripped = withoutPrefix.trim().trimEnd(':').trim()
    return stripped.equals("startup failed", ignoreCase = true) ||
        stripped.equals("compilation failed", ignoreCase = true)
}

/** The first meaningful raw compiler error, or a filtered diagnostic when none is available. */
internal fun firstErrorMessage(result: ParseResult): String? =
    firstCompilerCause(result.compilationUnit.errorCollector.errors.orEmpty())
        ?: result.diagnostics.firstOrNull { it.severity == ParserSeverity.ERROR }?.message

/**
 * Outcome of a compile that did not complete, with the thrown exception's message when it has one.
 * [stackOverflow] marks a compile abandoned because the compiler ran out of stack on deeply nested source.
 */
internal class CompileFailure(val message: String? = null, val stackOverflow: Boolean = false)

/**
 * Runs the compile, turning the failures the caller can report into a [CompileFailure]. A [StackOverflowError] is
 * one of them: the source nests too deeply for the compiler, which the nesting limit is meant to prevent.
 *
 * Residual risk: an overflow deep inside a one-time static initialiser (for example `ClassHelper`'s lazily built
 * shared `ClassNode`s) could leave a shared node half-built for the rest of the process. The limit keeps ordinary
 * input far from that; a compile on a dedicated big-stack thread would remove it and is not done here.
 */
internal fun compileCatching(compilationUnit: CompilationUnit, request: ParseRequest): CompileFailure? = try {
    compilationUnit.compile(request.compilePhase)
    null
} catch (e: CompilationFailedException) {
    compileLogger.debug { "Compilation failed for ${request.uri}: ${e.message}" }
    CompileFailure(e.message)
} catch (e: NoClassDefFoundError) {
    // A transform needed a class the server does not ship; surface it as a diagnostic for this
    // source instead of aborting the caller (e.g. workspace indexing).
    val cause = e.cause?.message?.let { " (caused by: $it)" }.orEmpty()
    val message = "NoClassDefFoundError: ${e.message}$cause"
    compileLogger.warn(e) { "Compilation of ${request.uri} hit a missing class" }
    CompileFailure(message)
} catch (e: StackOverflowError) {
    // Deeply nested source: the compile is abandoned and reported, never rethrown (an Error would crash the request).
    compileLogger.warn { "Compilation of ${request.uri} overflowed the stack" }
    CompileFailure(e.message, stackOverflow = true)
} finally {
    // The unit is cached with the result; don't keep the caller's job alive through it.
    compilationUnit.progressCallback = null
}

/**
 * Extracts the compiled [ModuleNode] matching [sourceUnitName], or the first non-stub module as fallback.
 */
internal fun extractAst(compilationUnit: CompilationUnit, sourceUnitName: String): ModuleNode? = try {
    // Stubs are not the user's code: they are never the module returned.
    val modules = compilationUnit.ast?.modules.orEmpty().filterNot { isStubSourceName(it.context?.name) }
    if (modules.isNotEmpty()) {
        // Deterministic module selection: find the module matching the requested source
        modules.find { module ->
            module.context?.name == sourceUnitName
        } ?: run {
            // Fallback to first module if no match (e.g., if source was parsed with different name)
            compileLogger.debug {
                "Requested source '$sourceUnitName' not found in ${modules.size} modules, using first"
            }
            modules.first()
        }
    } else {
        compileLogger.debug { "No modules available in compilation unit" }
        null
    }
} catch (e: CompilationFailedException) {
    compileLogger.debug { "Failed to extract AST: ${e.message}" }
    null
}

internal fun addFailureDiagnostic(
    diagnostics: MutableList<ParserDiagnostic>,
    compilationUnit: CompilationUnit,
    failure: CompileFailure?,
) {
    if (failure?.stackOverflow == true) {
        diagnostics.add(stackOverflowDiagnostic())
    } else {
        addMissingFailureDiagnostic(diagnostics, compilationUnit, failure?.message, failure != null)
    }
}

internal fun addMissingFailureDiagnostic(
    diagnostics: MutableList<ParserDiagnostic>,
    compilationUnit: CompilationUnit,
    failureMessage: String?,
    compilationFailed: Boolean,
) {
    // A failure explained only by "this project transform is not run" is already reported; no synthetic error
    val explained = diagnostics.any { it.code == ParserDiagnosticConverter.PROJECT_TRANSFORM_NOT_RUN }
    if (compilationFailed && !explained && diagnostics.none { it.severity == ParserSeverity.ERROR }) {
        // ErrorCollector.getLastError throws when nothing was collected, so read the list instead.
        val collectedCause = firstCompilerCause(compilationUnit.errorCollector.errors.orEmpty())
        val errorMessage = collectedCause ?: failureMessage ?: "Unknown error"
        diagnostics.add(
            ParserDiagnostic(
                range = ParserRange.point(0, 0),
                severity = ParserSeverity.ERROR,
                message = "$COMPILATION_FAILED_MESSAGE_PREFIX $errorMessage",
                source = "GroovyParser",
            ),
        )
    }
}

/** Shared only by the sequential attempts of a single parse. Both indexes depend on the primary text alone. */
internal class RetrySourceIndexes(private val primary: String) {
    private var complete: GroovyTokenIndex? = null

    private val snapshot = lazy(LazyThreadSafetyMode.NONE) { SourceSnapshot(primary) }

    fun snapshotFor(source: String): Lazy<SourceSnapshot> =
        if (source === primary) snapshot else lazy(LazyThreadSafetyMode.NONE) { SourceSnapshot(source) }

    fun tokensFor(source: String): GroovyTokenIndex {
        if (source !== primary) return GroovyTokenIndex.build(source)
        complete?.let { return it }

        val index = GroovyTokenIndex.build(source)
        // A failed lexer pass must not prevent a later attempt from recovering.
        if (index.hasCompleteLexicalCoverage) complete = index
        return index
    }
}
