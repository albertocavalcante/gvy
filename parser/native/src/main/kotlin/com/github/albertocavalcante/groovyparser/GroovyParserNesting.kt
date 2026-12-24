// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.api.GroovySourceNesting
import com.github.albertocavalcante.groovyparser.ast.NodeRelationshipTracker
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.visitor.RecursiveAstVisitor
import com.github.albertocavalcante.nativeapi.ExcludedSource
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import com.github.albertocavalcante.nativeapi.ParserRange
import com.github.albertocavalcante.nativeapi.ParserSeverity
import com.github.albertocavalcante.nativeapi.TOO_DEEPLY_NESTED_CODE
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import java.net.URI
import java.nio.file.Path

internal fun nestingReason(limit: Int) = "nested deeper than $limit levels"

internal fun overflowOutcome(request: ParseRequest) = ParseOutcome(
    requestedPhase = request.compilePhase,
    achievedPhase = Phases.INITIALIZATION,
    fallback = Fallback.TOO_DEEPLY_NESTED,
    fallbackReason = "the compiler ran out of stack on deeply nested source",
)

/** The error for a source too deeply nested to compile; [at] is the opener that first passed the limit, if known. */
internal fun tooDeeplyNestedDiagnostic(
    limit: Int,
    at: GroovySourceNesting.Position?,
    overflowed: Boolean = false,
): ParserDiagnostic {
    val cause = if (overflowed) "Nested too deeply for the compiler" else "Nested deeper than $limit levels"
    return ParserDiagnostic(
        range = at?.let { ParserRange.singleLine(it.line - 1, it.column, it.column + 1) } ?: ParserRange.point(0, 0),
        severity = ParserSeverity.ERROR,
        message = "$cause; analysis skipped for this file",
        source = "GroovyParser",
        code = TOO_DEEPLY_NESTED_CODE,
    )
}

/**
 * The result for a primary source that nests past [ParseRequest.maxNesting]: nothing is compiled, so there is no AST.
 * The unit and source unit are empty shells (nothing was added or run) that keep [ParseResult] total.
 */
internal fun tooDeeplyNestedResult(request: ParseRequest, at: GroovySourceNesting.Position): ParseResult {
    val unit = CompilationUnit()
    val config = CompilerConfiguration()
    val sourceUnit = SourceUnit(request.sourceUnitName, request.content, config, unit.classLoader, unit.errorCollector)
    val astModel = RecursiveAstVisitor(NodeRelationshipTracker())
    return ParseResult(
        ast = null,
        compilationUnit = unit,
        sourceUnit = sourceUnit,
        diagnostics = listOf(tooDeeplyNestedDiagnostic(request.maxNesting, at)),
        symbolTable = SymbolTable().also { it.buildFromVisitor(astModel) },
        astModel = astModel,
        outcome = ParseOutcome(
            requestedPhase = request.compilePhase,
            achievedPhase = Phases.INITIALIZATION,
            fallback = Fallback.TOO_DEEPLY_NESTED,
            fallbackReason = nestingReason(request.maxNesting),
        ),
    )
}

/** Applies [ParseRequest.maxNesting]: finds a too-deep primary source, and leaves too-deep other buffers out. */
internal object NestingBound {
    class Bounded(
        val primary: GroovySourceNesting.Position?,
        val request: ParseRequest,
        val locatorBuffers: Map<URI, String>,
        val excluded: List<ExcludedSource>,
    )

    fun apply(request: ParseRequest, locatorBuffers: Map<URI, String>): Bounded {
        val limit = request.maxNesting
        val primary = GroovySourceNesting.scan(request.content, limit).exceededAt
        if (primary != null) return Bounded(primary, request, locatorBuffers, emptyList())

        val tooDeep = (request.openSources + locatorBuffers).filterValues {
            GroovySourceNesting.scan(it, limit).exceededAt != null
        }.keys
        if (tooDeep.isEmpty()) return Bounded(null, request, locatorBuffers, emptyList())

        logger.debug { "Sources nested deeper than $limit excluded from compiling ${request.uri}: $tooDeep" }
        // A buffer and its disk copy are one source: both leave the unit, as for any source that fails the compile.
        val diskCopies = tooDeep.mapNotNull { uri ->
            runCatching { Path.of(uri).toAbsolutePath().normalize() }.getOrNull()
        }
            .toSet()
        val excludedOnDisk = request.workspaceSources.filter { it.toAbsolutePath().normalize() in diskCopies }.toSet()
        return Bounded(
            primary = null,
            request = request.copy(
                openSources = request.openSources.filterKeys { it !in tooDeep },
                workspaceSources = request.workspaceSources.filterNot { it in excludedOnDisk },
                excludedSources = request.excludedSources + excludedOnDisk,
            ),
            locatorBuffers = locatorBuffers.filterKeys { it !in tooDeep },
            excluded = tooDeep.map { ExcludedSource(it.toString(), nestingReason(limit)) },
        )
    }

    private val logger = KotlinLogging.logger {}
}
