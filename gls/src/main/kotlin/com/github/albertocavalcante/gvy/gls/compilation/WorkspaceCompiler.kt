package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.codehaus.groovy.ast.ModuleNode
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
 * Result of workspace compilation containing all compiled modules.
 */
data class WorkspaceCompilationResult(
    val modules: Map<URI, ModuleNode>,
    val errors: List<CompilationError>,
    val success: Boolean,
)

/**
 * Compiles the entire workspace together (instead of per-file) for full cross-file semantic resolution.
 *
 * This compiler addresses the limitation of single-file compilation by compiling all workspace files
 * together using the Groovy compiler's multi-source compilation capabilities. This enables:
 * - Full cross-file type resolution
 * - Cross-file method and field resolution
 * - Proper inheritance chain resolution across files
 *
 * The compiler uses the SEMANTIC_ANALYSIS phase (instead of just CANONICALIZATION) to achieve
 * full type resolution, accepting slower startup time for accuracy.
 *
 * Files compile in parallel on Dispatchers.Default, and every successful compile feeds the shared
 * [SemanticIndexer], so cross-file references cover files that were never opened.
 *
 * @param workerSessionManager The worker session manager for executing compilation
 * @param workspaceManager The workspace manager providing workspace sources and configuration
 * @param semanticIndexer The shared owner of the workspace semantic index
 */
class WorkspaceCompiler(
    private val workerSessionManager: WorkerSessionManager,
    private val workspaceManager: WorkspaceManager,
    private val semanticIndexer: SemanticIndexer,
    val dependencyGraph: DependencyGraph = DependencyGraph(),
    private val publications: CompilationPublicationService = CompilationPublicationService(
        ArtifactPublicationGuard(), null, workspaceManager, workerSessionManager,
    ),
    private val cacheService: CompilationCacheService? = null,
    private val symbolIndexer: SymbolIndexingService? = null,
) {
    private val logger = KotlinLogging.logger {}

    /**
     * Cached compilation results. Maps URI to compiled ModuleNode.
     * This cache is updated after each workspace compilation.
     */
    private class StoredModule(
        val module: ModuleNode,
        val lease: ArtifactPublicationGuard.Publication,
        val context: PublicationContextKey,
    )

    private val moduleCache = mutableMapOf<URI, StoredModule>()

    // Set once the eager workspace compile has run: from then on every workspace source has a document.
    @Volatile
    private var workspaceCompiled = false

    private var workspaceGeneration: Any = Any()

    private class PreparedFile(
        val path: Path,
        val authority: CompilationPublication,
        val semantic: SemanticIndexer.Publication,
    ) : AutoCloseable {
        override fun close() {
            try {
                semantic.close()
            } finally {
                authority.close()
            }
        }
    }

    private class FilePreparation(val uri: URI, val result: Result<PreparedFile>) : AutoCloseable {
        override fun close() { result.getOrNull()?.close() }
    }

    private class PreparedBatch : AutoCloseable {
        val files = mutableListOf<FilePreparation>()

        override fun close() {
            var failure: Throwable? = null
            files.forEach { prepared ->
                runCatching { prepared.close() }.exceptionOrNull()?.let { cause ->
                    val first = failure
                    if (first == null) failure = cause else if (first !== cause) first.addSuppressed(cause)
                }
            }
            failure?.let { throw it }
        }
    }

    /**
     * Compiles all workspace files together for full cross-file semantic resolution.
     *
     * This method:
     * 1. Collects all Groovy source files from the workspace
     * 2. Compiles them together using SEMANTIC_ANALYSIS phase
     * 3. Extracts the ModuleNode for each file
     * 4. Caches the results for later retrieval
     *
     * @return WorkspaceCompilationResult containing all compiled modules and any errors
     */
    suspend fun compileWorkspace(): WorkspaceCompilationResult = compileWorkspace(Dispatchers.Default)

    internal suspend fun compileWorkspace(compilationDispatcher: CoroutineDispatcher): WorkspaceCompilationResult {
        val generation = publications.guard.transaction { workspaceGeneration }
        return withContext(Dispatchers.IO) {
            val startTime = System.currentTimeMillis()
            logger.info { "Starting workspace compilation" }

            // Get all workspace sources
            val workspaceSources = workspaceManager.getWorkspaceSources()
            logger.info { "Found ${workspaceSources.size} workspace sources to compile" }

            if (workspaceSources.isEmpty()) {
                logger.info { "No workspace sources found, returning empty result" }
                return@withContext WorkspaceCompilationResult(
                    modules = emptyMap(),
                    errors = emptyList(),
                    success = true,
                )
            }

            // Compile all files together
            val result = compileFiles(workspaceSources, compilationDispatcher, generation)
            publications.guard.transaction {
                if (workspaceGeneration === generation) workspaceCompiled = true
            }

            val elapsed = System.currentTimeMillis() - startTime
            logger.info {
                "Workspace compilation completed in ${elapsed}ms: " +
                    "${result.modules.size} modules, ${result.errors.size} errors"
            }

            result
        }
    }

    /**
     * Re-derives the semantic documents of [uris] from the files on disk (after a watcher event, or once
     * the editor buffer a file followed is closed).
     *
     * A file that is gone, unreadable, not a `.groovy` source, or never existed (`untitled:`) loses its
     * document. An open file keeps following its buffer, and one whose document already matches the disk
     * is skipped. Each compile includes every workspace source, so many changed files (a branch switch)
     * get one workspace compile instead of one each. Without the eager workspace compile (the workspace is
     * over the configured size limit) only files that already have a document are refreshed.
     */
    suspend fun refreshFromDisk(uris: Collection<URI>) = refreshFromDisk(uris, null)

    internal suspend fun refreshFromDisk(
        uris: Collection<URI>,
        predecessor: CompilationPublicationService.Observation?,
    ) = withContext(Dispatchers.IO) {
        val stale = uris.filter { needsRefresh(it, predecessor) }
        when {
            stale.isEmpty() -> Unit
            workspaceCompiled && stale.size > BATCH_REFRESH_LIMIT -> compileWorkspace()
            else -> stale.filter { workspaceCompiled || semanticIndexer.wasIndexed(it) }.forEach { uri ->
                compileFileWithWorkspaceContext(
                    checkNotNull(UriPathConverter.toPath(uri)),
                    predecessor,
                )
            }
        }
    }

    /** Whether [uri]'s document must be rebuilt from disk; drops it when there is no source file to build from. */
    private fun needsRefresh(uri: URI, predecessor: CompilationPublicationService.Observation?): Boolean {
        publications.observe(uri, predecessor).use { observation ->
            if (semanticIndexer.followsBuffer(uri)) return false
            val path = UriPathConverter.toPath(uri)?.takeIf { it.extension.equals("groovy", ignoreCase = true) }
            // Read once: the file may vanish between a check and the read (a checkout in progress).
            val content = path?.let { runCatching { it.readText() }.getOrNull() }
            if (content == null) {
                publications.capture(observation, "", requireClosed = true).use { authority ->
                    publications.activate(authority)
                publications.commit(authority, hasStoredFacts = false) {
                        semanticIndexer.remove(uri)
                    symbolIndexer?.invalidate(uri)
                        moduleCache.remove(uri)
                        cacheService?.evictCached(uri)
                    }
                }
            }
            return content != null && !semanticIndexer.isCurrent(uri, content)
        }
    }

    /**
     * Gets the fully resolved ModuleNode for a file from the cache.
     *
     * @param uri The URI of the file
     * @return The ModuleNode if available, null otherwise
     */
    fun getResolvedModule(uri: URI): ModuleNode? {
        val stored = publications.guard.transaction { moduleCache[uri] } ?: return null
        var module: ModuleNode? = null
        publications.withCurrentReceipt(stored.lease, stored.context) {
            if (moduleCache[uri] === stored) module = stored.module
        }
        return module
    }

    internal fun invalidate(uri: URI) = publications.guard.transaction { moduleCache.remove(uri); Unit }

    internal fun clear() = publications.guard.transaction {
        moduleCache.clear()
        workspaceCompiled = false
        workspaceGeneration = Any()
    }

    /**
     * Compiles a list of workspace files together.
     *
     * This uses the Groovy compiler's ability to compile multiple sources in a single
     * compilation unit, which enables cross-file resolution.
     */
    private suspend fun compileFiles(
        sources: List<Path>,
        compilationDispatcher: CoroutineDispatcher,
        generation: Any,
    ): WorkspaceCompilationResult {
        val modules = mutableMapOf<URI, ModuleNode>()
        val errors = mutableListOf<CompilationError>()

        val results = PreparedBatch().use { batch ->
            val preparations = batch.files
            // Capture every file before exposing any child: queued work cannot borrow a later generation.
            for (source in sources) {
                currentCoroutineContext().ensureActive()
                preparations += prepareFile(source)
            }
            if (!publications.guard.transaction { workspaceGeneration === generation }) {
                return WorkspaceCompilationResult(emptyMap(), emptyList(), success = false)
            }
            coroutineScope {
                preparations.map { prepared ->
                    async(compilationDispatcher) { executePreparation(prepared) }.also { child ->
                        // An already-cancelled child may never enter its body or a body-level finally.
                        child.invokeOnCompletion { prepared.close() }
                    }
                }.awaitAll()
            }
        }

        // Process results
        results.forEach { result ->
            when (result) {
                is FileCompilationResult.Success -> {
                    modules[result.uri] = result.module
                }
                is FileCompilationResult.Failure -> {
                    errors.addAll(result.errors)
                }
            }
        }

        val success = errors.isEmpty()
        return WorkspaceCompilationResult(modules, errors, success)
    }

    /**
     * Compiles a single file with the full workspace context.
     *
     * The file is compiled with all workspace sources available to the compilation unit,
     * enabling cross-file resolution.
     */
    private suspend fun compileFileWithWorkspaceContext(
        sourcePath: Path,
        predecessor: CompilationPublicationService.Observation? = null,
    ): FileCompilationResult = prepareFile(sourcePath, predecessor).use { executePreparation(it) }

    private fun prepareFile(
        sourcePath: Path,
        predecessor: CompilationPublicationService.Observation? = null,
    ): FilePreparation {
        val uri = sourcePath.toUri()
        val observation = publications.observe(uri, predecessor)
        var semantic: SemanticIndexer.Publication? = null
        var prepared: PreparedFile? = null
        return try {
            val content = sourcePath.readText()
            val authority = publications.capture(observation, content, requireClosed = true)
            semantic = semanticIndexer.begin(uri)
            prepared = PreparedFile(sourcePath, authority, semantic)
            FilePreparation(uri, Result.success(prepared))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            FilePreparation(uri, Result.failure(failure))
        } finally {
            if (prepared == null) {
                try {
                    semantic?.close()
                } finally {
                    observation.close()
                }
            }
        }
    }

    private suspend fun executePreparation(prepared: FilePreparation): FileCompilationResult {
        currentCoroutineContext().ensureActive()
        return try {
            val ready = prepared.result.getOrThrow()
            val captured = ready.authority
            if (!publications.activate(captured)) {
                return failure(prepared.uri, "Compiler inputs changed before execution", "CONTEXT")
            }
            val uri = prepared.uri
            val content = captured.content
            val compilationContext = currentCoroutineContext()
            // Create parse request with SEMANTIC_ANALYSIS phase for full type resolution
            val parseRequest = ParseRequest(
                uri = uri,
                content = content,
                classpath = captured.inputs.classpath,
                sourceRoots = captured.inputs.sourceRoots,
                workspaceSources = captured.inputs.workspaceSources,
                openSources = captured.documents?.openSources?.filterKeys { it != uri }.orEmpty(),
                locatorCandidates = buildLocatorCandidates(uri, ready.path),
                compilePhase = Phases.SEMANTIC_ANALYSIS,
                checkCancelled = { compilationContext.ensureActive() },
            )

            // Parse using worker session
            val parseResult = captured.worker.session.parse(parseRequest)

            // Extract module
            val module = parseResult.ast
            if (module != null) {
                logger.debug { "Successfully compiled: $uri" }
                publishModule(ready, parseResult, module)
                FileCompilationResult.Success(uri, module)
            } else {
                removeFailedPublication(captured)
                val errorMessage = if (parseResult.diagnostics.isNotEmpty()) {
                    parseResult.diagnostics.joinToString("; ") { it.message }
                } else {
                    "No AST produced"
                }
                logger.warn { "Failed to compile $uri: $errorMessage" }
                failure(uri, errorMessage)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            prepared.result.getOrNull()?.authority?.let(::removeFailedPublication)
            logger.error(e) { "Exception compiling ${prepared.uri}" }
            failure(prepared.uri, e.message ?: "Unknown error: ${e.javaClass.simpleName}")
        }
    }

    private fun publishModule(prepared: PreparedFile, parsed: ParseResult, module: ModuleNode) {
        val captured = prepared.authority
        val uri = captured.lease.uri
        val content = captured.content
        val symbols = symbolIndexer?.prepare(content, parsed.astModel)
        val semantic = semanticIndexer.prepare(
            uri, content, module, parsed.outcome.achievedPhase, fromBuffer = false, context = captured.contextKey,
        )
        var semanticFailure: Throwable? = null
        publications.commit(captured) {
            // Cache-first readers must not see an older source or compiler environment beside these facts.
            cacheService?.getCachedWithContent(uri)?.takeIf {
                it.first != content || cacheService.getPublication(uri)?.contextKey != captured.contextKey
            }?.let { cacheService.evictCached(uri) }
            if (symbols != null) symbolIndexer.storePrepared(uri, symbols, captured.contextKey)
            moduleCache[uri] = StoredModule(module, captured.lease, captured.contextKey)
            semanticFailure = semanticIndexer.publishPrepared(prepared.semantic, semantic)
        }
        semanticFailure?.let { logger.warn(it) { "Failed to publish workspace semantic document for $uri" } }
    }

    private fun removeFailedPublication(captured: CompilationPublication) {
        val uri = captured.lease.uri
        publications.commit(captured, hasStoredFacts = false) {
            cacheService?.evictCached(uri)
            symbolIndexer?.invalidate(uri)
            semanticIndexer.retire(uri)
            moduleCache.remove(uri)
        }
    }

    private fun failure(uri: URI, message: String, phase: String = "SEMANTIC_ANALYSIS") =
        FileCompilationResult.Failure(listOf(CompilationError(uri, message, phase)))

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

    /**
     * Internal result type for individual file compilation.
     */
    private sealed class FileCompilationResult {
        data class Success(val uri: URI, val module: ModuleNode) : FileCompilationResult()
        data class Failure(val errors: List<CompilationError>) : FileCompilationResult()
    }

    private companion object {
        /** Changed files beyond which one workspace compile is cheaper than compiling each against it. */
        const val BATCH_REFRESH_LIMIT = 8
    }
}
