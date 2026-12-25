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
import java.security.MessageDigest
import java.util.HexFormat

internal fun nestingReason(limit: Int) = "nested deeper than $limit levels"

internal fun overflowOutcome(request: ParseRequest) = ParseOutcome(
    requestedPhase = request.compilePhase,
    achievedPhase = Phases.INITIALIZATION,
    fallback = Fallback.STACK_OVERFLOW,
    fallbackReason = "the compiler ran out of stack on deeply nested source",
)

/** The error for a source too deeply nested to compile; [at] is the opener that first passed the limit, if known. */
internal fun tooDeeplyNestedDiagnostic(limit: Int, at: GroovySourceNesting.Position?): ParserDiagnostic {
    val message =
        "Braces, brackets, parentheses and \${} nest deeper than $limit here; analysis skipped to stay responsive"
    return ParserDiagnostic(
        range = at?.let { ParserRange.singleLine(it.line - 1, it.column, it.column + 1) } ?: ParserRange.point(0, 0),
        severity = ParserSeverity.ERROR,
        message = message,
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

/**
 * Applies [ParseRequest.maxNesting]: finds a too-deep primary source, and leaves too-deep other buffers out.
 *
 * Verdicts are remembered per buffer text, so the open buffers a compile carries are lexed once, not on every compile.
 */
internal object NestingBound {
    class Bounded(
        val primary: GroovySourceNesting.Position?,
        val request: ParseRequest,
        val locatorBuffers: Map<URI, String>,
        val excluded: List<ExcludedSource>,
    )

    private const val MAX_REMEMBERED = 64
    private const val LOAD_FACTOR = 0.75f

    /** A text is remembered by its SHA-256 digest, never by the text: a buffer can be megabytes. */
    private data class Verdict(val digest: String, val limit: Int)

    /** The position of the opener past the limit, or null when the text is within it. Bounded, least recent out. */
    private val remembered = object : LinkedHashMap<Verdict, GroovySourceNesting.Position?>(
        MAX_REMEMBERED,
        LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Verdict, GroovySourceNesting.Position?>) =
            size > MAX_REMEMBERED
    }

    /** Number of texts actually lexed, for tests. */
    internal var scans = 0
        private set

    /** What the cache holds, for tests: digests, not texts. */
    internal fun rememberedKeys(): List<String> = synchronized(remembered) { remembered.keys.map { it.toString() } }

    private fun digestOf(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    fun exceededAt(text: String, limit: Int, checkCancelled: () -> Unit): GroovySourceNesting.Position? {
        val key = Verdict(digestOf(text), limit)
        synchronized(remembered) { if (remembered.containsKey(key)) return remembered[key] }
        val position = GroovySourceNesting.scan(text, limit, checkCancelled).exceededAt
        synchronized(remembered) {
            scans++
            remembered[key] = position
        }
        return position
    }

    fun apply(request: ParseRequest, locatorBuffers: Map<URI, String>): Bounded {
        val limit = request.maxNesting
        val check = request.checkCancelled
        val primary = exceededAt(request.content, limit, check)
        if (primary != null) return Bounded(primary, request, locatorBuffers, emptyList())

        // Open sources win over locator buffers for one URI, as in the compile (LocatingClassNodeResolver.install).
        val tooDeep = (locatorBuffers + request.openSources).filterValues { exceededAt(it, limit, check) != null }.keys
        if (tooDeep.isEmpty()) return Bounded(null, request, locatorBuffers, emptyList())

        logger.debug { "Sources nested deeper than $limit excluded from compiling ${request.uri}: $tooDeep" }
        // A buffer and its disk copy are one source: both leave the unit, whichever lookup would add the copy (the
        // workspace source list, the source roots, or the class locator all honour excludedSources).
        val diskCopies = tooDeep.mapNotNull { uri ->
            runCatching { Path.of(uri).toAbsolutePath().normalize() }.getOrNull()
        }.toSet()
        return Bounded(
            primary = null,
            request = request.copy(
                openSources = request.openSources.filterKeys { it !in tooDeep },
                workspaceSources = request.workspaceSources.filterNot { it.toAbsolutePath().normalize() in diskCopies },
                excludedSources = request.excludedSources + diskCopies,
            ),
            locatorBuffers = locatorBuffers.filterKeys { it !in tooDeep },
            excluded = tooDeep.map { ExcludedSource(it.toString(), nestingReason(limit), tooDeeplyNested = true) },
        )
    }

    private val logger = KotlinLogging.logger {}
}

/**
 * [request] without its other sources, and those sources as left out. An overflow in a unit with other sources is not
 * known to be this file's, so it is compiled alone once; only an overflow of the file by itself is reported against it.
 */
internal fun withoutOtherSources(
    request: ParseRequest,
    locatorBuffers: Map<URI, String>,
): Pair<ParseRequest, List<ExcludedSource>> {
    // Their disk copies go too, or a source root would load them back into the compile.
    val diskCopies = (request.openSources.keys + locatorBuffers.keys).mapNotNull { uri ->
        runCatching { Path.of(uri).toAbsolutePath().normalize() }.getOrNull()
    } + request.workspaceSources
    val alone = request.copy(
        openSources = emptyMap(),
        workspaceSources = emptyList(),
        workspaceClassLocator = null,
        excludedSources = request.excludedSources + diskCopies,
    )
    val left = request.openSources.keys + locatorBuffers.keys + request.workspaceSources
    return alone to left.map { ExcludedSource(it.toString(), OVERFLOW_ELSEWHERE_REASON, isolatedAfterOverflow = true) }
}

private const val OVERFLOW_ELSEWHERE_REASON = "the compiler ran out of stack; this file was compiled without it"

/**
 * The one error for a compiler stack overflow, at 0:0 because no opener is known. An error, not a notice: consumers
 * read success from the absence of errors, and a file with no AST is not a success. [isolated] is the number of other
 * sources left out while the file was compiled alone.
 */
internal fun stackOverflowDiagnostic(isolated: Int = 0): ParserDiagnostic {
    val others = when (isolated) {
        0 -> ""
        1 -> " (1 other file was left out while it was compiled alone)"
        else -> " ($isolated other files were left out while it was compiled alone)"
    }
    return ParserDiagnostic(
        range = ParserRange.point(0, 0),
        severity = ParserSeverity.ERROR,
        message = "Nesting is too deep for the compiler; analysis skipped for this file$others",
        source = "GroovyParser",
        code = TOO_DEEPLY_NESTED_CODE,
    )
}

/** The overflow error again, now saying how many other files were left out to compile this one alone. */
internal fun ParseResult.withIsolationCount(isolated: Int): ParseResult = if (outcome.fallback !=
    Fallback.STACK_OVERFLOW
) {
    this
} else {
    copy(diagnostics = diagnostics.filterNot { it.code == TOO_DEEPLY_NESTED_CODE } + stackOverflowDiagnostic(isolated))
}
