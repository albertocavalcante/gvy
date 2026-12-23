// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParserSeverity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.codehaus.groovy.control.Phases
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Error encountered during workspace compilation.
 */
data class CompilationError(val uri: URI, val message: String, val phase: String)

/**
 * Result of workspace compilation. It names the files that produced an AST but does not hold the ASTs: each keeps its
 * whole compilation unit alive, so holding every file's would undo the bound on memory (#1571).
 */
data class WorkspaceCompilationResult(val compiled: Set<URI>, val errors: List<CompilationError>, val success: Boolean)

/**
 * Compiles every workspace file with cross-file resolution of types, members and inheritance.
 *
 * Each file gets a compilation unit of its own. A class of another workspace file is looked up in the symbol index
 * when the compiler asks for it, and only the file declaring it joins the unit, as for an interactive snapshot. The
 * cost of a file therefore follows what it refers to, not the size of the workspace (#1571).
 *
 * Files compile to SEMANTIC_ANALYSIS, in parallel on Dispatchers.Default, and every successful compile feeds the
 * shared [SemanticIndexer], so cross-file references cover files that were never opened.
 *
 * @param workerSessionManager The worker session manager for executing compilation
 * @param workspaceManager The workspace manager providing workspace sources and configuration
 * @param semanticIndexer The shared owner of the workspace semantic index
 * @param ownership Publication fence shared with the other artifacts of the same files
 * @param symbolIndexer Finds the file declaring a class. The classes of a source it has no index for are read from
 *   the file instead
 */
class WorkspaceCompiler(
    private val workerSessionManager: WorkerSessionManager,
    private val workspaceManager: WorkspaceManager,
    private val semanticIndexer: SemanticIndexer,
    val dependencyGraph: DependencyGraph = DependencyGraph(),
    private val ownership: ArtifactOwnership = ArtifactOwnership(),
    private val symbolIndexer: SymbolIndexingService? = null,
) {
    private val logger = KotlinLogging.logger {}

    // Set once the eager workspace compile has run: from then on every workspace source has a document.
    private val workspaceCompiled = OnceFlag()

    /**
     * Compiles every workspace file and publishes its semantic document. Sources the symbol index does not cover
     * yet are indexed first, so the others can find their classes.
     *
     * @return the files that compiled and any errors
     */
    suspend fun compileWorkspace(): WorkspaceCompilationResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        logger.info { "Starting workspace compilation" }

        // One workspace model for the whole batch: sources, classpath and roots agree (H1)
        val workspace = workspaceManager.current()
        val workspaceSources = workspace.sources
        logger.info { "Found ${workspaceSources.size} workspace sources to compile" }

        if (workspaceSources.isEmpty()) {
            logger.info { "No workspace sources found, returning empty result" }
            return@withContext WorkspaceCompilationResult(
                compiled = emptySet(),
                errors = emptyList(),
                success = true,
            )
        }

        symbolIndexer?.indexAllWorkspaceSources(unindexed(workspaceSources).map { it.toUri() })
        val result = compileFiles(workspaceSources, workspace)
        workspaceCompiled.set()

        val elapsed = System.currentTimeMillis() - startTime
        logger.info {
            "Workspace compilation completed in ${elapsed}ms: " +
                "${result.compiled.size} files, ${result.errors.size} errors"
        }

        result
    }

    /**
     * Re-derives the semantic documents of [uris] from the files on disk (after a watcher event, or once
     * the editor buffer a file followed is closed).
     *
     * A file that is gone, unreadable, not a `.groovy` source, or never existed (`untitled:`) loses its
     * document. An open file keeps following its buffer, and one whose document already matches the disk
     * is skipped. Many changed files (a branch switch) get one workspace compile, which also refreshes the files
     * that refer to them. Without the eager workspace compile (the workspace is over the configured size limit)
     * only files that already have a document are refreshed.
     */
    suspend fun refreshFromDisk(uris: Collection<URI>) = withContext(Dispatchers.IO) {
        val stale = uris.filter(::needsRefresh)
        when {
            stale.isEmpty() -> Unit
            workspaceCompiled.isSet && stale.size > BATCH_REFRESH_LIMIT -> compileWorkspace()
            else -> {
                val compiled = stale.filter { workspaceCompiled.isSet || it in semanticIndexer }
                if (compiled.isEmpty()) return@withContext
                val workspace = workspaceManager.current()
                val unindexed = unindexedClasses(workspace.sources, workspace)
                compiled.forEach { compileFile(checkNotNull(UriPathConverter.toPath(it)), workspace, unindexed) }
            }
        }
    }

    /** Whether [uri]'s document must be rebuilt from disk; drops it when there is no source file to build from. */
    private fun needsRefresh(uri: URI): Boolean {
        // Owned before the open check: a reopen in between makes this removal stale (#1184).
        val ticket = ownership.begin(uri)
        if (semanticIndexer.followsBuffer(uri)) return false
        val path = UriPathConverter.toPath(uri)?.takeIf { it.extension.equals("groovy", ignoreCase = true) }
        // Read once: the file may vanish between a check and the read (a checkout in progress).
        val content = path?.let { runCatching { it.readText() }.getOrNull() }
        if (content == null) {
            ownership.commit(ticket) { if (!semanticIndexer.followsBuffer(uri)) semanticIndexer.remove(uri) }
        }
        return content != null && !semanticIndexer.isCurrent(uri, content)
    }

    /** The [sources] whose classes the symbol index cannot find: not indexed yet, or open and not compiled yet. */
    private fun unindexed(sources: List<Path>): List<Path> =
        sources.filter { symbolIndexer?.getSymbolIndex(it.toUri()) == null }

    /**
     * The files declaring each top-level class of the [unindexed] ones among [sources], by fully qualified name. A file
     * open in the editor is indexed by its own compile, which at startup comes later than this one.
     */
    private suspend fun unindexedClasses(sources: List<Path>, workspace: WorkspaceModel): Map<String, List<Path>> =
        coroutineScope {
            unindexed(sources)
                .map { source ->
                    async(Dispatchers.Default) { declaredClasses(source, workspace).map { it to source } }
                }
                .awaitAll().flatten().groupBy({ it.first }, { it.second })
        }

    /** The top-level classes [source] declares on disk; none when it cannot be read or parsed. */
    private suspend fun declaredClasses(source: Path, workspace: WorkspaceModel): List<String> = try {
        val request = ParseRequest(
            uri = source.toUri(),
            content = source.readText(),
            classpath = workspace.classpath,
            sourceRoots = workspace.sourceRoots,
            locatorCandidates = buildLocatorCandidates(source.toUri(), source),
            compilePhase = Phases.CONVERSION,
        )
        workerSessionManager.parse(request).ast?.classes.orEmpty().filter { it.outerClass == null }.map { it.name }
    } catch (e: Exception) {
        rethrowIfCancellationOrError(e)
        logger.warn(e) { "Cannot read the classes of $source" }
        emptyList()
    }

    /** Compiles [sources] in parallel, each in its own unit. */
    private suspend fun compileFiles(sources: List<Path>, workspace: WorkspaceModel): WorkspaceCompilationResult {
        val unindexed = unindexedClasses(sources, workspace)
        val results = coroutineScope {
            // Dispatchers.Default: compiling is CPU-bound
            sources.map { source -> async(Dispatchers.Default) { compileFile(source, workspace, unindexed) } }
                .awaitAll()
        }
        val errors = results.flatMap { it.errors }
        return WorkspaceCompilationResult(
            compiled = results.filter { it.compiled }.mapTo(LinkedHashSet()) { it.uri },
            errors = errors,
            success = errors.isEmpty(),
        )
    }

    /** Compiles one file with the classes it refers to, found in the symbol index or among the [unindexed] ones. */
    private suspend fun compileFile(
        sourcePath: Path,
        workspace: WorkspaceModel,
        unindexed: Map<String, List<Path>>,
    ): FileCompilationResult {
        val uri = sourcePath.toUri()
        val publication = semanticIndexer.begin(uri)

        return try {
            // Read file content
            val content = sourcePath.readText()

            // Build locator candidates for this file
            val locatorCandidates = buildLocatorCandidates(uri, sourcePath)

            // Create parse request with SEMANTIC_ANALYSIS phase for full type resolution
            val parseRequest = ParseRequest(
                uri = uri,
                content = content,
                classpath = workspace.classpath,
                sourceRoots = workspace.sourceRoots,
                locatorCandidates = locatorCandidates,
                compilePhase = Phases.SEMANTIC_ANALYSIS,
                workspaceClassLocator = { name ->
                    symbolIndexer?.classLocator(sourcePath)?.invoke(name).orEmpty() +
                        unindexed[name].orEmpty().filter { it != sourcePath }
                },
            )

            // Parse using worker session
            val parseResult = workerSessionManager.parse(parseRequest)

            // Extract module
            val module = parseResult.ast
            if (module != null) {
                logger.debug { "Successfully compiled: $uri" }
                semanticIndexer.publish(
                    publication,
                    content,
                    module,
                    parseResult.outcome.achievedPhase,
                    fromBuffer = false,
                )
                val errors = parseResult.diagnostics.filter { it.severity == ParserSeverity.ERROR }.map {
                    CompilationError(uri, it.message, "SEMANTIC_ANALYSIS")
                }
                FileCompilationResult(uri, compiled = true, errors)
            } else {
                val errorMessage = if (parseResult.diagnostics.isNotEmpty()) {
                    parseResult.diagnostics.joinToString("; ") { it.message }
                } else {
                    "No AST produced"
                }
                logger.warn { "Failed to compile $uri: $errorMessage" }
                semanticAnalysisFailure(uri, errorMessage)
            }
        } catch (e: Exception) {
            rethrowIfCancellationOrError(e) // cancellation is not a compile error of this file
            logger.error(e) { "Exception compiling $uri" }
            semanticAnalysisFailure(uri, e.message ?: "Unknown error: ${e.javaClass.simpleName}")
        } finally {
            publication.close()
        }
    }

    private fun semanticAnalysisFailure(uri: URI, message: String) = FileCompilationResult(
        uri,
        compiled = false,
        listOf(CompilationError(uri = uri, message = message, phase = "SEMANTIC_ANALYSIS")),
    )

    /**
     * Builds locator candidates for a source file.
     * These help the compiler locate the source unit during error reporting.
     */
    private fun buildLocatorCandidates(uri: URI, sourcePath: Path): Set<String> {
        val candidates = mutableSetOf<String>()
        candidates += uri.toString()
        candidates += uri.path
        candidates += sourcePath.toString()
        candidates += sourcePath.toAbsolutePath().toString()
        return candidates
    }

    /** One file's outcome: whether it produced an AST, and its errors. The AST itself is not kept. */
    private class FileCompilationResult(val uri: URI, val compiled: Boolean, val errors: List<CompilationError>)

    private companion object {
        /** Changed files beyond which the whole workspace is compiled again instead of only those files. */
        const val BATCH_REFRESH_LIMIT = 8
    }
}
