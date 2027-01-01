// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.common.cache.ThreadSafeLRUCache
import com.github.albertocavalcante.gvy.gls.providers.symbols.buildDocumentOutline
import com.github.albertocavalcante.gvy.gls.services.DocumentIncarnation
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.utils.runSuspendCatching
import com.github.albertocavalcante.gvy.gls.version.TargetGroovyVersion
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseResult
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * Orchestrates the Groovy compilation process, handling caching,
 * async coordination, and delegation to the worker sessions.
 */
data class CompilationOrchestratorDependencies(
    val cacheService: CompilationCacheService,
    val workerSessionManager: WorkerSessionManager,
    val workspaceManager: WorkspaceManager,
    val symbolIndexer: SymbolIndexingService,
    val parseAccessor: ParseResultAccessor,
    val resultMapper: CompilationResultMapper,
    val ioDispatcher: CoroutineDispatcher,
    val errorHandler: CompilationErrorHandler,
    val semanticIndexer: SemanticIndexer? = null,
    val dependencyGraph: DependencyGraph? = null,
    /** Open editor buffers; [CompilationOrchestrator.ensureCompiled] compiles these before falling back to disk. */
    val documentProvider: DocumentProvider? = null,
    /**
     * Owns compiles started on behalf of [CompilationOrchestrator.ensureCompiled] waiters, so a cancelled request
     * stops waiting without cancelling the work other waiters share.
     */
    val waiterScope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    /** Listed copies an open buffer under another spelling stands for (#1446): not compiled beside it. */
    val shadowed: () -> Set<URI> = { emptySet() },
    /** The Groovy version a file is meant to run on, or null when unknown; its version diagnostics follow it. */
    val targetOf: (URI) -> TargetGroovyVersion? = { null },
    val workspaceCompilation: () -> Boolean = { true },
) {
    /** An explicit minimal request stays minimal even when workspace compilation is enabled. */
    internal fun modeFor(requested: ParseMode = ParseMode.WORKSPACE): ParseMode =
        if (workspaceCompilation()) requested else ParseMode.MINIMAL
}

/** Inputs the legacy caller has already selected before it checks the result cache. */
internal class CompilationRequestContext(
    val ticket: ArtifactOwnership.Ticket,
    val workspace: WorkspaceModel,
    val document: DocumentCompileContext,
)

class CompilationOrchestrator(private val dependencies: CompilationOrchestratorDependencies) {
    private val cacheService = dependencies.cacheService
    private val workerSessionManager = dependencies.workerSessionManager
    private val workspaceManager = dependencies.workspaceManager
    private val symbolIndexer = dependencies.symbolIndexer
    private val parseAccessor = dependencies.parseAccessor
    private val resultMapper = dependencies.resultMapper
    private val documentProvider = dependencies.documentProvider
    private val ioDispatcher = dependencies.ioDispatcher
    private val errorHandler = dependencies.errorHandler
    private val semanticIndexer = dependencies.semanticIndexer
    private val dependencyGraph = dependencies.dependencyGraph
    private val waiterScope = dependencies.waiterScope
    private val shadowed = dependencies.shadowed
    private val ownership = cacheService.ownership
    internal val snapshots = SnapshotAcquirer(dependencies) { uri, workspace ->
        getWorkspaceSourcesForCompilation(uri, workspace)
    }

    internal val repairs = CompletionRepairs(dependencies) { uri, workspace ->
        getWorkspaceSourcesForCompilation(uri, workspace)
    }

    private val logger = KotlinLogging.logger {}

    /** Bounded per-file log deduplication for degraded compiles; cleared on invalidation and shutdown. */
    internal val degradations = DegradationLog()

    /** Where a compile's text came from, which decides what must still hold when it publishes. */
    private enum class Origin {
        /** An open editor buffer: publishes only while that same open/close lifecycle is current. */
        BUFFER,

        /** The file on disk: never publishes over a buffer opened meanwhile. */
        DISK,

        /** Text supplied by a caller for a file that is not open. */
        UNMANAGED,
    }

    /**
     * The ownership a compile takes before it reads any input: a cache/symbol ticket and a semantic publication,
     * acquired together so no invalidation can fall between them. Retired work publishes nothing, and [isValid]
     * is checked inside the same commit, so a buffer closed (or reopened) meanwhile cannot be republished.
     */
    private class Claim(
        val ticket: ArtifactOwnership.Ticket,
        val publication: SemanticIndexer.Publication?,
        val isValid: () -> Boolean,
    )

    private data class CompilationInput(val uri: URI, val content: String, val claim: Claim)

    /**
     * [incarnation]: for [Origin.BUFFER], the lifecycle the text was read from, captured with that text.
     * [snapshot]: that buffer state, when known; its version orders this compile's writes (#1383).
     */
    private fun claim(
        uri: URI,
        origin: Origin,
        incarnation: DocumentIncarnation? = null,
        snapshot: DocumentSnapshot? = null,
    ): Claim {
        val version = snapshot?.version
        val order = if (origin == Origin.BUFFER && incarnation != null && version != null) {
            BufferOrder(incarnation, version) { documentProvider?.getSnapshot(uri) === snapshot }
        } else {
            null
        }
        val (ticket, publication) = ownership.acquire(uri, order) { semanticIndexer?.begin(uri) }
        val isValid: () -> Boolean = when (origin) {
            Origin.BUFFER -> {
                { incarnation != null && documentProvider?.getIncarnation(uri) === incarnation }
            }
            Origin.DISK -> {
                { documentProvider?.getSnapshot(uri) == null }
            }
            Origin.UNMANAGED -> {
                { true }
            }
        }
        return Claim(ticket, publication, isValid)
    }

    /** Stops compiles started for waiters (server shutdown); later waiters fail fast. */
    fun shutdown() {
        waiterScope.cancel()
        degradations.clearAll()
        cacheService.clear()
    }

    /**
     * Compiles Groovy source code and returns the result.
     */
    suspend fun compile(uri: URI, content: String, compilePhase: Int = Phases.CANONICALIZATION): CompilationResult {
        val buffer = documentProvider?.getBuffer(uri)
        val incarnation = buffer?.incarnation
        // Ordered only when the caller's text is the buffer's: other text has no version of its own
        val snapshot = buffer?.snapshot?.takeIf { it.content == content }
        val claim = claim(uri, if (incarnation != null) Origin.BUFFER else Origin.UNMANAGED, incarnation, snapshot)
        return claim.publication.use { compile(uri, content, compilePhase, claim) }
    }

    private suspend fun compile(uri: URI, content: String, compilePhase: Int, claim: Claim): CompilationResult =
        workerSessionManager.editorCompilations.enter().use { compileClaimed(uri, content, compilePhase, claim) }

    private suspend fun compileClaimed(uri: URI, content: String, compilePhase: Int, claim: Claim): CompilationResult {
        logger.debug { "Compiling: $uri (phase=$compilePhase)" }
        val publication = claim.publication

        return runCatching {
            // One workspace model supplies this compile's key and inputs (H1). It may already be newer than
            // the claim; a retirement in between rejects the publication (#1184).
            val workspace = workspaceManager.current()
            // This document's classpath and key from that one model: a selected target's own (#1235)
            val context = workspaceManager.compileContextFor(uri, content, workspace).captureClasspath()

            val requester = CompilationRequestContext(claim.ticket, workspace, context)
            val mode = dependencies.modeFor()
            val cachedResult = cacheService.getForCompile(
                uri,
                content,
                requester,
                compilePhase,
                mode,
            )
            if (cachedResult != null) {
                // Check for suspicious Script node
                val job = currentCoroutineContext()
                val isSuspiciousScriptNode = parseAccessor.isSuspiciousScript(uri, cachedResult) { job.ensureActive() }

                if (isSuspiciousScriptNode) {
                    logger.info { "Cached result has suspicious Script node for $uri, re-compiling" }
                    performCompilation(
                        CompilationInput(uri, content, claim),
                        workspace,
                        compilePhase,
                        mode,
                        context = context,
                    )
                } else {
                    logger.debug { "Using cached parse result for: $uri" }
                    // The symbol index may be absent or older than this result (e.g. after invalidation).
                    // Semantics follow the symbol commit: published only when this ticket's index is current
                    val indexed = symbolIndexer.ensureIndexed(claim.ticket, content) { cachedResult.astModel } != null
                    cachedResult.ast?.takeIf { indexed }?.let {
                        publication?.let { token ->
                            semanticIndexer?.publish(token, content, it, cachedResult.outcome.achievedPhase)
                        }
                    }
                    resultMapper.map(cachedResult, content, dependencies.targetOf(uri))
                }
            } else {
                performCompilation(CompilationInput(uri, content, claim), workspace, compilePhase, mode, context)
            }
        }.getOrElse { throwable ->
            when (throwable) {
                is CancellationException, is ResponseErrorException -> throw throwable
                is Exception -> errorHandler.handleException(throwable, uri)
                else -> throw throwable
            }
        }
    }

    /** A companion edit during indexing must not silently cancel diagnostics for an unchanged target. */
    private suspend fun parseForPublication(
        input: CompilationInput,
        workspace: WorkspaceModel,
        phase: Int,
        mode: ParseMode,
        context: DocumentCompileContext?,
    ): Pair<CapturedCompilation, ParseResult> {
        val (uri, content, claim) = input
        // Recapture companions only. Never refresh the ticket that protects the original target read.
        var source = SnapshotSource(dependencies, uri, claim.ticket, workspace)
        repeat(MAX_RESOLUTIONS) {
            val capture = CapturedCompilation(
                { target, model -> getWorkspaceSourcesForCompilation(target, model, logBounded = true) },
                source,
                content,
                phase,
                mode,
                context,
            )
            capture.parseAfterIndex(retainScriptInputs = phase >= Phases.CANONICALIZATION)?.let { return capture to it }
            currentCoroutineContext().ensureActive()
            val fresh = SnapshotSource(dependencies, uri, claim.ticket, workspace)
            if (!capture.canRefreshCompanions(fresh)) throw contentModified(uri)
            source = fresh
        }
        throw contentModified(uri)
    }

    private suspend fun performCompilation(
        input: CompilationInput,
        workspace: WorkspaceModel,
        compilePhase: Int = Phases.CANONICALIZATION,
        parseMode: ParseMode,
        context: DocumentCompileContext? = null,
    ): CompilationResult {
        val (uri, content, claim) = input
        val (capture, parseResult) = parseForPublication(input, workspace, compilePhase, parseMode, context)
        var published = false

        try {
            degradations.record(uri, parseResult.outcome, logger)

            val ast = parseResult.ast
            val proof = capture.locatorProof(parseResult)

            if (ast != null) {
                val symbols = symbolIndexer.prepare(content, parseResult.astModel)
                val outcome = parseResult.outcome
                val fallback = capture.takeIf { outcome.typesUnresolved && outcome.fallback != null }
                val scriptProof = capture.scriptProof(parseResult)
                val outline = buildCanonicalScriptOutline(symbols, uri, content, scriptProof, capture.isOpenBuffer)
                val entry = CachedParse(
                    content,
                    parseResult,
                    capture.context.fingerprint,
                    parseMode,
                    fallback = fallback,
                    locatorProof = proof,
                    canonicalScriptProof = scriptProof,
                    canonicalScriptOutline = outline,
                )
                published = cacheService.publishCompile(claim.ticket, entry, {
                    claim.isValid() && proof?.isCurrent() != false
                }) {
                    symbolIndexer.install(uri, symbols)
                }

                val publication = claim.publication
                if (published && publication != null) {
                    semanticIndexer?.publish(publication, content, ast, parseResult.outcome.achievedPhase)
                } else if (!published) {
                    logger.debug { "Discarded the result of a retired compile of $uri" }
                }
            }

            if (proof?.isCurrent() == false) {
                throw contentModified(uri)
            }
            return resultMapper.map(parseResult, content, dependencies.targetOf(uri))
        } finally {
            if (!published) parseResult.closeClassLoaderQuietly(logger)
        }
    }

    /**
     * Compile a transient version without updating cache.
     */
    suspend fun compileTransient(uri: URI, content: String, compilePhase: Int = Phases.CANONICALIZATION): ParseResult {
        logger.debug { "Transient compile: $uri" }
        val source = SnapshotSource(dependencies, uri)
        val capture = CapturedCompilation(
            { target, model -> getWorkspaceSourcesForCompilation(target, model) },
            source,
            content,
            compilePhase,
            dependencies.modeFor(),
        )
        if (!capture.isCurrent()) throw contentModified(uri)
        val result = capture.parse()
        var delivered = false
        try {
            if (!capture.isCurrent()) throw contentModified(uri)
            currentCoroutineContext().ensureActive()
            delivered = true
            return result
        } finally {
            if (!delivered) result.compilationUnit.classLoader.close()
        }
    }

    /**
     * Start or share a compatible compilation. The first creating scope owns the work: cancelling
     * another coroutine that only awaits it does not cancel it. A cancelled owner retires the job.
     */
    fun compileAsync(scope: CoroutineScope, uri: URI, content: String): Deferred<CompilationResult> {
        val buffer = documentProvider?.getBuffer(uri)
        val identity = CompilationIdentity(
            content,
            workspaceManager.fingerprintFor(uri),
            // Different requested text still originated while this buffer was open.
            buffer?.snapshot,
            buffer?.incarnation,
            workerSessionManager.selectedVersion,
        )
        return scheduleCompilation(scope, uri, identity).deferred
    }

    private fun scheduleCompilation(
        scope: CoroutineScope,
        uri: URI,
        identity: CompilationIdentity,
    ): PendingCompilation {
        // Acquire before exposing queued work, without nesting semantic and registry map locks.
        val incarnation = identity.incarnation
        val claim = claim(
            uri,
            if (incarnation != null) Origin.BUFFER else Origin.UNMANAGED,
            incarnation,
            identity.document,
        )
        val publication = claim.publication
        var created = false
        var retainedPublication = false
        try {
            val pending = cacheService.registerPending(uri, identity, claim.ticket) {
                scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
                    compile(uri, identity.content, Phases.CANONICALIZATION, claim)
                }.also { created = true }
            }
            val deferred = pending.deferred
            if (created) {
                deferred.invokeOnCompletion { publication?.close() }
                retainedPublication = true
            }
            deferred.start()
            return pending
        } finally {
            if (!retainedPublication) publication?.close()
        }
    }

    /**
     * Awaits shared work. A cancelled caller propagates its own cancellation; otherwise a job that ended by
     * cancellation is classified, and the caller re-resolves. Work this waiter starts is owned by
     * [waiterScope], not by the request: cancelling one request (a client does so on every superseded hover)
     * does not cancel the compile its co-waiters are sharing.
     */
    private suspend fun awaitShared(uri: URI, identity: CompilationIdentity): Awaited {
        val pending = scheduleCompilation(waiterScope, uri, identity)
        val cause = try {
            // A retirement wakes this waiter at once, not after the stale compile returns (#1429)
            pending.awaitUnlessRetired()?.let { return Awaited.Done(it) }
            null
        } catch (e: CancellationException) {
            e
        }
        // Woken by the retirement signal or by the job's cancellation: both are classified alike (#1390)
        currentCoroutineContext().ensureActive()
        ensureRunning()
        val documentUnchanged = documentProvider?.getSnapshot(uri) === identity.document
        val ownerCancelled = ownership.isCurrent(pending.ticket) && documentUnchanged
        logger.debug(cause) {
            "Compilation of $uri was ${if (ownerCancelled) "cancelled by its owner" else "retired"}; " +
                "resolving its current inputs again"
        }
        return if (ownerCancelled) Awaited.OwnerCancelled else Awaited.Retired
    }

    /**
     * Ensures a file is compiled, either by awaiting active compilation or fetching from cache.
     * Validates configuration fingerprint for cache coherency (Issue #743).
     *
     * Shared work that is retired while this caller waits is never retried with its old inputs: the open
     * buffer, pending work, cache and disk are resolved again, so a buffer closed meanwhile is answered from
     * disk. After [MAX_RESOLUTIONS] retirements the caller gets ContentModified, not a cancellation it did
     * not ask for; cancellations by the shared job's owner alone do not count toward that bound (#1343).
     */
    suspend fun ensureCompiled(uri: URI): CompilationResult? {
        ensureRunning()
        return resolveBounded(uri) { resolveCompiled(uri) }
    }

    /**
     * Compiles [snapshot], a buffer the caller read itself, under the same policy as [ensureCompiled]: shared
     * work retired meanwhile is retried with the newest buffer text this service knows, never leaking a
     * cancellation the caller did not ask for, and ends in ContentModified after [MAX_RESOLUTIONS] attempts.
     */
    suspend fun ensureCompiled(uri: URI, snapshot: DocumentSnapshot): CompilationResult {
        ensureRunning()
        var current = snapshot
        val result = resolveBounded(uri) {
            val buffer = documentProvider?.getBuffer(uri)?.takeIf { it.snapshot === current }
            val identity = CompilationIdentity(
                current.content,
                workspaceManager.fingerprintFor(uri),
                current,
                buffer?.incarnation,
                workerSessionManager.selectedVersion,
            )
            awaitShared(uri, identity).also { outcome ->
                if (outcome !is Awaited.Done) documentProvider?.getSnapshot(uri)?.let { current = it }
            }
        }
        return checkNotNull(result) { "Shared compilation of $uri completed without a result" }
    }

    /** After [shutdown] waiters are cancelled at once instead of re-resolving into a stopped scope. */
    private fun ensureRunning() {
        if (!waiterScope.isActive) throw CancellationException("The compilation service is shut down")
    }

    @Suppress("ReturnCount") // Multiple cache and validation checks require early returns
    private suspend fun resolveCompiled(uri: URI): Awaited {
        // An open buffer is the source of truth: it may be unsaved, untitled, or newer than the file on
        // disk or the cached parse, and didOpen compiles it in a background job that may not have
        // started yet. Resolve its identity before selecting any pending job.
        documentProvider?.getBuffer(uri)?.let { buffer ->
            val identity = CompilationIdentity(
                buffer.snapshot.content,
                workspaceManager.fingerprintFor(uri),
                buffer.snapshot,
                buffer.incarnation,
                workerSessionManager.selectedVersion,
            )
            return awaitShared(uri, identity)
        }

        // One model for this resolution: the fingerprint validates the cache and keys any disk compile
        val workspace = workspaceManager.current()
        val configFingerprint = workspaceManager.fingerprintFor(uri, workspace)

        cacheService.getPendingCompilation(
            uri,
            configFingerprint,
            workerSessionManager.selectedVersion,
        )?.let { pending ->
            return awaitShared(uri, pending.identity)
        }

        // A closed file's entry is retired when its buffer closes or the file changes, so it follows the disk
        cacheService.getCachedWithContent(uri, configFingerprint)?.let { (content, parseResult) ->
            logger.debug { "Using cached result for: $uri" }
            return Awaited.Done(resultMapper.mapFromCache(parseResult, content, dependencies.targetOf(uri)))
        }

        // Use on-demand compilation from disk if file exists
        // This handles cases where file is in symbol index but not yet opened/compiled
        val path = runCatching { Path.of(uri) }.getOrNull()
        if (path != null && Files.exists(path) && Files.isRegularFile(path)) {
            logger.debug { "Compiling from disk on-demand: $uri" }
            // Publishes only while no buffer is open, checked inside the commit: a reopen meanwhile wins.
            val claim = claim(uri, Origin.DISK)
            // Read the model again now the ticket is taken, as the buffer path does: a change published
            // before this read retires the ticket, so a compile on an older model cannot publish (#1422).
            val compileWorkspace = workspaceManager.current()
            return Awaited.Done(
                claim.publication.use {
                    try {
                        val content = withContext(ioDispatcher) {
                            Files.readString(path)
                        }
                        // Use MINIMAL mode for on-demand navigation requests to avoid workspace-wide recompiles
                        performCompilation(
                            CompilationInput(uri, content, claim),
                            compileWorkspace,
                            parseMode = ParseMode.MINIMAL,
                        )
                    } catch (e: CancellationException) {
                        throw e // the request was cancelled; not a failure to compile
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        // On-demand disk compilation boundary: worker/compiler failures degrade to null
                        logger.error(e) { "Failed to compile from disk for $uri: ${e.message}" }
                        null
                    }
                },
            )
        }

        logger.debug { "No compilation found for $uri (not cached, not compiling, not on disk)" }
        return Awaited.Done(null)
    }

    /**
     * Gets workspace sources, using bounded selection when dependency info is available.
     * Falls back to full workspace sources for files without dependency info.
     *
     * @param uri The file being compiled
     * @param logBounded Whether to log when bounded selection is used (for debugging)
     * @return List of workspace source paths to include in compilation
     */
    private fun getWorkspaceSourcesForCompilation(
        uri: URI,
        workspace: WorkspaceModel,
        logBounded: Boolean = false,
    ): List<Path> {
        val sources = if (dependencyGraph?.hasInfo(uri) == true) {
            val boundedUris = dependencyGraph.getCompilationSources(uri)
            if (logBounded) {
                logger.debug { "Using bounded workspace sources for $uri: ${boundedUris.size} files" }
            }
            workspaceManager.getBoundedWorkspaceSources(boundedUris, workspace)
        } else {
            workspace.sources
        }
        // A buffer open under another spelling already carries its file: its listed disk copy would be a second
        // definition of every class in it (#1446).
        val hidden = shadowed()
        return if (hidden.isEmpty()) sources else sources.filterNot { it.toUri() in hidden }
    }
}

private suspend fun buildCanonicalScriptOutline(
    symbols: SymbolIndexingService.Prepared,
    uri: URI,
    content: String,
    scriptProof: CanonicalScriptProof?,
    isOpenBuffer: Boolean,
): CanonicalScriptOutline? {
    if (scriptProof == null || !isOpenBuffer) return null
    return runSuspendCatching {
        val fileSymbols = symbols.index.getSymbols(uri)
        if (fileSymbols.size <= CanonicalScriptOutline.MAX_SYMBOLS) {
            CanonicalScriptOutline.from(buildDocumentOutline(fileSymbols, TextIndex(content)))
        } else {
            null
        }
    }.getOrNull()
}

internal fun ParseResult.closeClassLoaderQuietly(logger: KLogger) {
    runCatching { compilationUnit.classLoader.close() }
        .onFailure { failure ->
            rethrowIfCancellationOrError(failure)
            logger.debug(failure) { "Failed to close unpublished compilation classloader" }
        }
}

internal fun Collection<ParseResult>.closeClassLoadersQuietly(logger: KLogger) {
    forEach { it.closeClassLoaderQuietly(logger) }
}

/**
 * Deduplicates degraded-compilation INFO logs per URI in a bounded LRU map, and evicts entries on
 * invalidation, cache clears, and shutdown so closed/deleted URIs never accumulate.
 */
internal class DegradationLog(maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val entries = ThreadSafeLRUCache<URI, ParseOutcome>(maxEntries)

    fun record(uri: URI, outcome: ParseOutcome, logger: KLogger) {
        if (!outcome.isDegraded) {
            entries.remove(uri)
            return
        }
        if (entries.put(uri, outcome) != outcome) {
            logger.info { outcome.describe(uri.toString()) }
        }
    }

    fun clear(uri: URI) {
        entries.remove(uri)
    }

    fun clearAll() {
        entries.clear()
    }

    val size: Int
        get() = entries.size()

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 4_096
    }
}

internal fun compilationLocatorCandidates(uri: URI, sourcePath: Path?): Set<String> {
    val candidates = mutableSetOf<String>()
    candidates += uri.toString()
    uri.path?.let(candidates::add)
    sourcePath?.let { path ->
        candidates += path.toString()
        candidates += path.toAbsolutePath().toString()
    }
    return candidates
}

internal fun contentModified(uri: URI) = ResponseErrorException(
    ResponseError(ResponseErrorCode.ContentModified, "Compilation of $uri kept being invalidated", null),
)

/** Retirements of awaited work tolerated before a caller is told the content changed. */
private const val MAX_RESOLUTIONS = 3

/** Owner cancellations re-resolved without counting retirements, bounded so no waiter loops forever (#1343). */
private const val MAX_OWNER_CANCELLATIONS = 10

private val boundedLogger = KotlinLogging.logger {}

/**
 * Runs [attempt] until it answers. Retirements count toward [MAX_RESOLUTIONS]; owner cancellations re-resolve
 * without counting, up to [MAX_OWNER_CANCELLATIONS]. Either bound ends in ContentModified, and every round
 * first checks that the caller's own request is still active.
 */
private suspend fun resolveBounded(uri: URI, attempt: suspend () -> Awaited): CompilationResult? {
    var retirements = 0
    var ownerCancellations = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        when (val outcome = attempt()) {
            is Awaited.Done -> return outcome.result
            Awaited.Retired -> if (++retirements >= MAX_RESOLUTIONS) throw contentModified(uri)
            Awaited.OwnerCancelled -> if (++ownerCancellations >= MAX_OWNER_CANCELLATIONS) {
                boundedLogger.debug {
                    "$uri: owner cancelled the shared compile $ownerCancellations times; reporting ContentModified"
                }
                throw contentModified(uri)
            }
        }
    }
}

/** How awaiting shared work ended for a waiter that is itself still active. */
private sealed interface Awaited {
    /** An answer: shared work's result, or a cache, disk or no-file resolution ([result] may be null). */
    class Done(val result: CompilationResult?) : Awaited

    /** Invalidation or a configuration change made the job's ticket stale, or the waiter's document changed. */
    data object Retired : Awaited

    /**
     * The job's owner cancelled it (a superseded diagnostics run, for example) while its ticket stayed
     * current and the waiter's document did not change: nothing the waiter depends on moved (#1343).
     */
    data object OwnerCancelled : Awaited
}
