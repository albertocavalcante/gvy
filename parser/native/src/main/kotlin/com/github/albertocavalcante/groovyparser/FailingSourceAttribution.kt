// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.internal.CompilerMessageSource
import com.github.albertocavalcante.groovyparser.internal.ParserDiagnosticConverter
import com.github.albertocavalcante.nativeapi.ExcludedDeclaration
import com.github.albertocavalcante.nativeapi.ExcludedSource
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.control.messages.SyntaxErrorMessage
import java.net.URI
import java.nio.file.Path

private const val UNATTRIBUTED_ERROR_REASON =
    "an open buffer was dropped because the compile failed with an error no source could be blamed for"

internal typealias Recompile = (ParseRequest, List<ExcludedSource>, SourceLookup) -> ParseResult

/**
 * Other sources of the compilation unit whose errors failed it, and whether some error could not be
 * attributed to any source.
 */
internal data class FailingSources(
    val open: Set<URI>,
    val workspace: Set<Path>,
    val unattributed: Boolean,
    val excludedSources: List<ExcludedSource>,
) {
    companion object {
        /** Detach locations before retry closes the failed unit. Never infer a class from a filename. */
        fun captureExclusions(
            result: ParseResult,
            request: ParseRequest,
            workspace: Set<Path>,
            reasons: Map<String, String>,
        ): List<ExcludedSource> {
            val declarations = mutableMapOf<String, ExcludedDeclaration>()
            val files = workspace.filter { reasons[it.toString()]?.startsWith("unable to resolve class ") == true }
                .associateBy { it.toAbsolutePath().normalize() }
            if (files.isNotEmpty()) {
                val uses = result.excludedConstructorUses(request)
                result.compilationUnit.ast.modules.forEach { module ->
                    val path = module.context?.name?.let(::locatorPath) as? Path ?: return@forEach
                    val file = files[path] ?: return@forEach
                    val topLevel = module.classes.filter { it.outerClass == null }
                    val type = topLevel.singleOrNull()
                        ?: topLevel.singleOrNull { it.name in uses }
                        ?: return@forEach
                    if (!type.isScript && type.lineNumber > 0) {
                        val uri = file.toUri().toString()
                        declarations[file.toString()] = ExcludedDeclaration(
                            type.name,
                            uri,
                            type.lineNumber - 1,
                            uses[type.name].orEmpty(),
                        )
                    }
                }
            }
            return reasons.map { (source, reason) ->
                ExcludedSource(
                    source,
                    reason,
                    declaration = declarations[source],
                )
            }
        }
    }
}

/**
 * Attributes [result]'s errors to the open buffers and workspace files that caused them. Locators
 * are compared as normalized paths: workspace files are named after their path, and a file the class
 * loader pulled in from a source root is named by its `file:` URL.
 */
internal fun failingOtherSources(
    request: ParseRequest,
    result: ParseResult,
    locatorBuffers: Map<URI, String>,
): FailingSources {
    val errors = result.compilationUnit.errorCollector.errors.orEmpty()
    val requestKey = fileKey(request.uri)
    val openByKey = (request.openSources.keys + locatorBuffers.keys).associateBy { fileKey(it) }
    val workspaceByKey = request.workspaceSources.associateBy { it.toAbsolutePath().normalize() }
    val locatedByIdentity = LocatingClassNodeResolver.addedBy(result.compilationUnit).associateBy(::sourceIdentity)
    val open = mutableSetOf<URI>()
    val workspace = mutableSetOf<Path>()
    val reasons = linkedMapOf<String, String>()
    var unattributed = false
    for (message in errors) {
        val locator = CompilerMessageSource.locator(message)
        when (locator) {
            null -> unattributed = true
            else -> {
                val key = locatorPath(locator)
                if (key == requestKey || locator == request.sourceUnitName) continue
                // A buffer and its disk copy are one source: both leave the unit, under one reason.
                // A file the class locator added (#1425) fails the unit like a workspace source does; a file
                // Groovy found by its name, or a stub, is not the locator's and is left to the other rules.
                val (buffer, disk) = otherSourceFor(key, openByKey, workspaceByKey, locatedByIdentity)
                if (buffer != null) open.add(buffer)
                if (disk != null) workspace.add(disk)
                val source = buffer?.toString() ?: disk?.toString()
                val reason = (message as? SyntaxErrorMessage)?.cause?.originalMessage
                    ?: ParserDiagnosticConverter.textOf(message)
                if (source != null) reasons.putIfAbsent(source, ParseOutcome.truncate(reason))
            }
        }
    }
    return FailingSources(
        open,
        workspace,
        unattributed,
        FailingSources.captureExclusions(result, request, workspace, reasons),
    )
}

/**
 * The recompile of a file whose unit overflowed, or null when there is nothing left to take away. An overflow in a
 * unit with other sources is not known to be this file's: they leave first, then source lookup is switched off,
 * since a file found under a source root can overflow too.
 */
internal fun retryAfterOverflow(
    request: ParseRequest,
    owner: ParseResultOwner,
    excluded: List<ExcludedSource>,
    lookup: SourceLookup,
    recompile: Recompile,
): ParseResult? = when {
    owner.result.outcome.fallback != Fallback.STACK_OVERFLOW -> null
    hasOtherSources(request) -> {
        val (alone, others) = withoutOtherSources(request, lookup.buffers)
        owner.replaceWith {
            recompile(alone, excluded + others, lookup.copy(buffers = emptyMap(), reason = AttemptReason.OVERFLOW))
        }.withIsolationCount(others.size)
    }
    request.sourceRoots.isNotEmpty() && !lookup.isolated -> owner.replaceWith {
        recompile(
            request,
            excluded,
            lookup.copy(buffers = emptyMap(), isolated = true, reason = AttemptReason.OVERFLOW),
        )
    }
    else -> null
}

internal fun hasOtherSources(request: ParseRequest): Boolean =
    request.openSources.isNotEmpty() || request.workspaceSources.isNotEmpty() || request.workspaceClassLocator != null

internal fun withSourceEvidence(result: ParseResult, excluded: List<ExcludedSource>): ParseResult = result.copy(
    outcome = result.outcome.copy(
        excludedSources = excluded,
        // Those stubbed on an earlier round are already in the outcome; this unit's locator was not asked for them.
        unlocatedClasses =
        (result.outcome.unlocatedClasses + LocatingClassNodeResolver.unlocatedBy(result.compilationUnit)).distinct(),
    ),
)

private fun otherSourceFor(
    key: Any,
    openByKey: Map<Any, URI>,
    workspaceByKey: Map<Path, Path>,
    locatedByIdentity: Map<Path, Path>,
): Pair<URI?, Path?> {
    val buffer = openByKey[key]
    val located = (key as? Path)?.let { path -> locatedByIdentity[sourceIdentity(path)] }
    val bufferPath = (key as? Path)?.takeIf { buffer != null }
    return buffer to (workspaceByKey[key] ?: located ?: bufferPath)
}

internal fun dropUnattributedBuffers(
    request: ParseRequest,
    locatorBuffers: Map<URI, String>,
): Pair<ParseRequest, List<ExcludedSource>> {
    val uris = request.openSources.keys + locatorBuffers.keys
    val dropped = uris.map { ExcludedSource(it.toString(), UNATTRIBUTED_ERROR_REASON) }
    val paths = uris.mapNotNull { uri -> runCatching { Path.of(uri) }.getOrNull() }
    val identities = paths.mapTo(HashSet(), ::sourceIdentity)
    return request.copy(
        openSources = emptyMap(),
        workspaceSources = request.workspaceSources.filterNot { sourceIdentity(it) in identities },
        excludedSources = request.excludedSources + paths,
    ) to dropped
}

/** A `file:` URI as a normalized path (decoded, platform case rules); other URIs unchanged. */
internal fun fileKey(uri: URI): Any = if (uri.scheme.equals("file", ignoreCase = true)) {
    runCatching { Path.of(uri).toAbsolutePath().normalize() }.getOrDefault(uri)
} else {
    uri
}
