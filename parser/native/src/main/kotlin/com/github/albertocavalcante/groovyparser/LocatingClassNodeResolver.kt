// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.control.ClassNodeResolver.LookupResult
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.control.io.StringReaderSource
import java.net.URI
import java.nio.file.Path

/** A source unit name as a normalized path: a plain path, or a `file:` URL for loader-found sources. */
internal fun locatorPath(locator: String): Any = if (locator.startsWith("file:")) {
    runCatching { Path.of(URI(locator)).toAbsolutePath().normalize() }.getOrDefault(locator)
} else {
    runCatching { Path.of(locator).toAbsolutePath().normalize() }.getOrDefault(locator)
}

internal fun sourceIdentity(path: Path): Path =
    runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }

/**
 * Groovy's class lookup, then the workspace class index (#1425): a name Groovy cannot find on the classpath or as
 * a file named after it is looked up by its exact fully qualified name (including nested `$` names, never stripping
 * `$` to guess an enclosing outer class, #3172), and the one file declaring it is added to the unit, from its open
 * buffer when it has one. Groovy then compiles it and resolves the name from it, as it does for a file it finds by
 * name. Excluded sources are never added, so a file that failed the unit stays out on the recompile.
 *
 * A class the unit declares, or a file already in the unit, is never the answer, whether this lookup, Groovy's own
 * or the request put it there (#3140). Once a file is in the unit, its own members probe names such as
 * `Outer2$Specification`. Answering those with the file again, or with another file declaring `Outer2`, compiles the
 * class twice; the duplicate gets its file excluded, and the class ends up unresolved.
 *
 * Added files resolve through this resolver too, as a hierarchy needs, so at most [MAX_LOCATED_SOURCES] files are
 * added per compile; a name past the cap is left unresolved and recorded, so [MissingClassStubs] stubs it and
 * [com.github.albertocavalcante.nativeapi.ParseOutcome.unlocatedClasses] reports it.
 */
internal class LocatingClassNodeResolver(
    private val locator: (String) -> List<Path>,
    excludedSources: Set<Path>,
    private val buffers: Map<Path, Pair<URI, String>>,
) : AnalysisClassNodeResolver() {
    private val excluded = excludedSources.mapTo(HashSet(), ::sourceIdentity)
    private val added = LinkedHashSet<Path>()
    private val inUnit = HashSet<Path>()
    private var requestSourcesRecorded = false
    private val unlocated = LinkedHashSet<String>()

    override fun resolveName(name: String, compilationUnit: CompilationUnit): LookupResult? {
        val found = super.resolveName(name, compilationUnit) ?: return located(name, compilationUnit)
        if (found.isSourceUnit) recordInUnit(found.sourceUnit)
        return found
    }

    private fun located(name: String, unit: CompilationUnit): LookupResult? {
        // The request's sources are all in the unit before the first name is resolved; later ones are recorded as
        // they are answered, because their classes are only declared once Groovy has parsed them.
        if (!requestSourcesRecorded) unit.iterator().forEach(::recordInUnit)
        requestSourcesRecorded = true
        val path = newFileDeclaring(name, unit) ?: return null
        if (added.size >= MAX_LOCATED_SOURCES) {
            // Past the cap the class stays unresolved here and is recorded; MissingClassStubs stubs it by this exact
            // name on its next pass. Answering with a stand-in instead would also answer Groovy's nested-class
            // probes (`C32$String`) and capture every simple name below the cut.
            unlocated.add(name.substringBefore('$'))
            return null
        }
        added.add(path)
        inUnit.add(sourceIdentity(path))
        val buffer = buffers[sourceIdentity(path)]
        val source = if (buffer == null) {
            unit.addSource(path.toUri().toURL())
        } else {
            // Named as addWorkspaceSources names an open buffer, so a failure is attributed to the buffer.
            val (uri, text) = buffer
            val config = unit.configuration
            unit.addSource(
                SourceUnit(
                    uri.path ?: uri.toString(),
                    StringReaderSource(text, config),
                    config,
                    unit.classLoader,
                    unit.errorCollector,
                ),
            )
        }
        source.recordOrigin(AstOrigin.LOCATED)
        return LookupResult(source, null)
    }

    /** A file declaring [name], when neither it, its enclosing top-level class, nor the file is in [unit] yet. */
    private fun newFileDeclaring(name: String, unit: CompilationUnit): Path? {
        val topLevel = name.substringBefore('$')
        val alreadyDeclared = unit.ast.getClass(name) != null ||
            (topLevel != name && unit.ast.getClass(topLevel) != null)
        return if (alreadyDeclared) {
            null
        } else {
            locator(name).map { it.toAbsolutePath().normalize() }
                .firstOrNull { sourceIdentity(it) !in excluded && sourceIdentity(it) !in inUnit }
        }
    }

    private fun recordInUnit(source: SourceUnit) {
        (locatorPath(source.name) as? Path)?.let { inUnit.add(sourceIdentity(it)) }
    }

    companion object {
        /** Located files a compile may add before the rest of a chain is left unresolved. */
        const val MAX_LOCATED_SOURCES = 32

        /** Installs the analysis policy's resolver on [unit], with the lookup when [request] carries a locator. */
        fun install(unit: CompilationUnit, request: ParseRequest, locatorBuffers: Map<URI, String>) {
            val locator = request.workspaceClassLocator ?: return AnalysisClassNodeResolver.install(unit)
            val buffers = (locatorBuffers + request.openSources).entries.mapNotNull { (uri, text) ->
                runCatching { sourceIdentity(Path.of(uri)) to (uri to text) }.getOrNull()
            }.toMap()
            unit.classNodeResolver = LocatingClassNodeResolver(locator, request.excludedSources, buffers)
        }

        /** The files [unit]'s class locator added, so only they are attributed as its failing sources. */
        fun addedBy(unit: CompilationUnit): Set<Path> =
            (unit.classNodeResolver as? LocatingClassNodeResolver)?.added.orEmpty()

        /** The names [unit]'s class locator left unresolved at the cap. */
        fun unlocatedBy(unit: CompilationUnit): List<String> =
            (unit.classNodeResolver as? LocatingClassNodeResolver)?.unlocated?.toList().orEmpty()
    }
}
