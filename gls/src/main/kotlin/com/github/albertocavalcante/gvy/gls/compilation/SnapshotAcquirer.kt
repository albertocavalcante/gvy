// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.codehaus.groovy.control.CompilationFailedException
import java.io.Closeable
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.URI
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap

/** The exact parse and the producer whose inputs must still be current to answer a query from it. */
internal class OwnedSnapshot(val capture: CapturedCompilation, val snapshot: CompiledDocumentSnapshot) {
    fun outcome(): SnapshotAcquisition {
        if (!capture.isCurrent()) return SnapshotAcquisition.Stale
        val parsed = snapshot.parseResult
        val parsedSuccessfully = parsed.ast != null && parsed.isSuccessful
        return if (parsedSuccessfully && !parsed.outcome.isDegraded && parsed.outcome.achievedPhase >= capture.phase) {
            SnapshotAcquisition.Ready(snapshot, capture::isCurrent)
        } else {
            SnapshotAcquisition.Partial(snapshot, capture::isCurrent)
        }
    }
}

/** Owns an uncached loader until a waiter receives it, or all possible recipients have gone. */
internal class PendingDelivery(private val uri: URI) {
    private var waiters = 0
    private var enrollmentClosed = false
    private var undelivered: Closeable? = null

    /** Called under the registry's URI lock; only increments the reservation count. */
    @Synchronized
    fun enroll() {
        check(!enrollmentClosed)
        waiters++
    }

    @Synchronized
    fun hold(loader: Closeable) {
        check(undelivered == null && !enrollmentClosed)
        undelivered = loader
    }

    /** A repair may be borrowed again while another waiter or the cache still holds the loader. */
    @Synchronized
    fun retain(): Boolean {
        if (waiters == 0 || undelivered == null) return false
        waiters++
        return true
    }

    fun finishEnrollment() = update { enrollmentClosed = true }

    fun leave(delivered: Boolean) = update {
        check(waiters > 0)
        waiters--
        if (delivered) undelivered = null
    }

    private fun update(change: () -> Unit) {
        val discarded = synchronized(this) {
            change()
            if (enrollmentClosed && waiters == 0) undelivered.also { undelivered = null } else null
        }
        try {
            discarded?.close()
        } catch (error: IOException) {
            // Cleanup can run in a deferred completion handler or while a caller's cancellation is unwinding.
            logger.warn(error) { "Failed to close unpublished compilation loader for $uri" }
        }
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}

/** A detached record of the lookup and editor inputs used by an on-demand compile. */
internal class ClassLookupProof(
    source: SnapshotSource,
    private val self: Path?,
    private val answers: Map<String, List<ClassLocation>>,
) {
    private val symbols = source.dependencies.symbolIndexer
    private val ownership = source.dependencies.cacheService.ownership
    private val ticket = source.ticket
    private val provider = source.dependencies.documentProvider
    private val documents = source.documents.mapValues { WeakReference(it.value) }

    fun isCurrent(): Boolean = ownership.inputsCurrent(ticket) &&
        documents.all { (uri, snapshot) -> snapshot.get()?.let { provider?.getSnapshot(uri) === it } == true } &&
        answers.all { (name, answer) -> symbols.classLocator.find(name, self) == answer }
}

/** Take the retirement fence before reading any editor, workspace or disk source. */
internal class SnapshotSource(
    val dependencies: CompilationOrchestratorDependencies,
    val uri: URI,
    val ticket: ArtifactOwnership.Ticket = dependencies.cacheService.ownership.begin(uri),
    val workspace: WorkspaceModel = dependencies.workspaceManager.current(),
    val publication: Deferred<Boolean>? = null,
) {
    private val provider = dependencies.documentProvider
    private val buffers = provider?.withLifecycleLock { provider.getBuffer(uri) to provider.snapshotIdentities() }
    val buffer = buffers?.first
    val documents = buffers?.second.orEmpty()
    private val worker = dependencies.workerSessionManager.current()

    private fun sameDocuments(other: Map<URI, DocumentSnapshot>): Boolean =
        documents.size == other.size && documents.all { (uri, state) -> other[uri] === state }

    private fun sameBuffers(other: SnapshotSource): Boolean =
        buffer?.incarnation === other.buffer?.incarnation && sameDocuments(other.documents)

    fun matches(other: SnapshotSource): Boolean = workspace === other.workspace &&
        ticket.sharesInputs(other.ticket) && sameBuffers(other)

    fun workerCurrent(): Boolean = dependencies.workerSessionManager.current() === worker

    fun canRetryWith(other: SnapshotSource, published: Boolean): Boolean = buffer != null &&
        (published || worker !== other.worker || workspace !== other.workspace) &&
        sameBuffers(other) && other.isCurrent()

    fun isCurrent(): Boolean = dependencies.workspaceManager.current() === workspace &&
        provider?.getIncarnation(uri) === buffer?.incarnation &&
        sameDocuments(provider?.snapshotIdentities().orEmpty()) &&
        dependencies.cacheService.ownership.inputsCurrent(ticket)

    fun canRefreshCompanions(other: SnapshotSource): Boolean =
        workspace === other.workspace && worker === other.worker && ticket.sharesInputs(other.ticket) &&
            buffer?.incarnation === other.buffer?.incarnation &&
            documents[uri] === other.documents[uri] && other.isCurrent()

    fun unlessRetired(outcome: SnapshotAcquisition) = if (isCurrent()) outcome else SnapshotAcquisition.Stale
}

/**
 * One worker invocation's inputs. Editor snapshots are compared by identity, including equal-text reopens.
 * Disk inputs use the owning fence's conservative retirement check, including implicit source-root reads.
 */
internal class CapturedCompilation(
    private val selectSources: (URI, WorkspaceModel) -> List<Path>,
    private val source: SnapshotSource,
    val content: String,
    val phase: Int,
    val mode: ParseMode,
    resolvedContext: DocumentCompileContext? = null,
) {
    private val dependencies = source.dependencies
    val uri: URI get() = source.uri
    val isOpenBuffer: Boolean get() = source.buffer?.snapshot?.content == content
    val delivery = PendingDelivery(uri)
    val ticket: ArtifactOwnership.Ticket get() = source.ticket
    private val workspace = source.workspace
    private val ownership = dependencies.cacheService.ownership
    private val sourcePath = UriPathConverter.toPath(uri)
    private val workspaceManager = dependencies.workspaceManager
    private val session = dependencies.cacheService.interactiveFacts.captureWorker(dependencies.workerSessionManager)
    val context = resolvedContext ?: workspaceManager.compileContextFor(uri, content, workspace).captureClasspath()
    private val sources = selectedSources()
    private var scriptInputs: ScriptSelectionInputs? = null

    // A disk navigation request can itself be minimal in workspace mode. Keep the published
    // source list in that request's freshness proof unless the user opted out of workspace analysis.
    private fun selectedSources() =
        if (dependencies.workspaceCompilation()) selectSources(uri, workspace) else emptyList()
    private val lookups = ConcurrentHashMap<String, List<ClassLocation>>()

    /** Repeated lookups see their first answer, including a miss and the indexed text identity. */
    private fun locate(name: String): List<Path> = lookups.computeIfAbsent(name) {
        dependencies.symbolIndexer.classLocator.find(it, sourcePath)
    }.map { it.path }

    /** Constant-time check under the ownership fence, including watched source changes outside the selected list. */
    fun ticketsCurrent(): Boolean = ownership.inputsCurrent(ticket)

    // Keep the full selection for freshness. Above the interactive budget pass open overlays and
    // let Groovy request closed declarations through the index instead of compiling every disk file.
    private val largeWorkspace = mode == ParseMode.WORKSPACE && sources.size > MAX_INTERACTIVE_SOURCES
    private val overSourceBudget = OnceFlag()
    private val usesLargeWorkspace: Boolean get() = largeWorkspace || overSourceBudget.isSet
    private val onDemand: Boolean get() = mode == ParseMode.MINIMAL || usesLargeWorkspace

    private fun parseLargeWorkspace(request: ParseRequest): ParseResult {
        val result = session.parse(request)
        if (result.outcome.unlocatedClasses.isEmpty()) return result

        // The resolver hit its source cap with a known declaration still pending. A partial
        // hierarchy would turn a real inherited member into a stub. Retry the original input once.
        result.compilationUnit.classLoader.close()
        request.checkCancelled()
        if (!isCurrent()) throw contentModified(uri)
        return session.parse(request.copy(workspaceSources = sources, workspaceClassLocator = null))
    }

    /** A miss is also evidence: indexing a new declaration must retire the old answer. */
    fun locatorProof(parsed: ParseResult): ClassLookupProof? {
        if (!onDemand) return null
        val isolated = usesLargeWorkspace && lookups.isEmpty() && source.documents.keys.all { it == uri }
        if (isolated && declaresOnlyLocalTypes(parsed)) return null
        return ClassLookupProof(source, sourcePath, lookups.toMap())
    }

    // A single module can still depend on a .class loaded before the locator is consulted.
    // Only unqualified declarations naming nothing outside their own file are independent.
    private fun declaresOnlyLocalTypes(parsed: ParseResult): Boolean {
        if (!parsed.isSuccessful || parsed.outcome.isDegraded || source.buffer == null) return false
        val module = parsed.ast ?: return false
        if (parsed.compilationUnit.ast.modules.size != 1 || module.classes.any { it.isScript }) return false
        val local = module.classes.mapTo(mutableSetOf("class", "interface", "enum", "trait")) { it.name }
        return NamesInText(content, includeCalledNames = true).simple.all { it in local }
    }

    fun isCurrent(): Boolean {
        if (!ticketsCurrent()) return false
        return context == workspaceManager.compileContextFor(uri, content, workspace) &&
            sources == selectedSources() &&
            lookups.all { (name, answer) ->
                dependencies.symbolIndexer.classLocator.find(name, sourcePath) == answer
            } &&
            dependencies.workerSessionManager.current() === session && source.isCurrent()
    }

    fun canRefreshCompanions(other: SnapshotSource): Boolean = source.canRefreshCompanions(other) &&
        dependencies.workerSessionManager.current() === session &&
        context == workspaceManager.compileContextFor(uri, content, workspace) &&
        sources == selectedSources()

    /** A current fallback still belongs to the workspace, retirement and classpath its requester selected. */
    fun canServe(requester: CompilationRequestContext): Boolean = workspace === requester.workspace &&
        ticket.sharesInputs(requester.ticket) &&
        context == requester.document &&
        isCurrent()

    /** Reuse the original producer, including the retirement stamp and resolver answers it actually observed. */
    fun canShare(producer: CapturedCompilation): Boolean = phase == producer.phase && mode == producer.mode &&
        content == producer.content && source.matches(producer.source) && context == producer.context &&
        session === producer.session && sources == producer.sources && producer.isCurrent()

    suspend fun parse(): ParseResult = parseAfterIndex() ?: throw contentModified(uri)
    internal fun scriptProof(result: ParseResult): CanonicalScriptProof? {
        val classpath = result.classpathInputs
        val available = classpath != null && classpath.classpath == context.classpath &&
            classpath.classpathStamps.none { it == null }
        val eligible = mode == ParseMode.WORKSPACE && available && result.isCanonicalScript(uri)
        return scriptInputs?.takeIf { eligible }?.let { CanonicalScriptProof(this, it) }
    }

    /** Null means the original capture retired during the wait, before dispatch. */
    suspend fun parseAfterIndex(retainScriptInputs: Boolean = false): ParseResult? =
        dependencies.workerSessionManager.editorCompilations.enter().use { parseWhileActive(retainScriptInputs) }

    private suspend fun parseWhileActive(retainScriptInputs: Boolean): ParseResult? {
        val job = currentCoroutineContext()
        job.ensureActive()
        val openSources = source.documents.filterKeys { it != uri }.mapValues { it.value.content }
        val captureInputs = retainScriptInputs && mode == ParseMode.WORKSPACE && !largeWorkspace
        val request = ParseRequest(
            uri = uri,
            content = content,
            classpath = context.classpath,
            defaultStarImports = context.defaultStarImports,
            sourceRoots = workspace.sourceRoots,
            workspaceSources = if (largeWorkspace) emptyList() else sources,
            openSources = openSources,
            locatorCandidates = compilationLocatorCandidates(uri, sourcePath),
            compilePhase = phase,
            parseMode = mode,
            checkCancelled = { job.ensureActive() },
            workspaceClassLocator = if (onDemand) ::locate else null,
            captureClasspathInputs = captureInputs,
        )
        if (largeWorkspace) return parseLargeWorkspace(request)
        val cache = dependencies.cacheService
        val waited = cache.coldIndexGate.await(mode, sources.size) {
            cache.interactiveFacts.missingResidentPaths(sources, session)
        }
        job.ensureActive()
        if (waited && !isCurrent()) return null
        return cache.interactiveFacts.parse(
            request,
            session,
            onBudgetExceeded = { overBudgetRequest ->
                overSourceBudget.trySet()
                parseLargeWorkspace(
                    overBudgetRequest.copy(
                        workspaceSources = emptyList(),
                        workspaceClassLocator = ::locate,
                        captureClasspathInputs = false,
                    ),
                )
            },
        ) { digests, paths ->
            if (retainScriptInputs) {
                scriptInputs = ScriptSelectionInputs.capture(request, digests, paths) { job.ensureActive() }
            }
        }
    }
}

internal class SnapshotAcquirer(
    private val dependencies: CompilationOrchestratorDependencies,
    private val selectSources: (URI, WorkspaceModel) -> List<Path>,
) {
    private val cache = dependencies.cacheService

    suspend fun acquire(uri: URI, phase: Int, mode: ParseMode): SnapshotAcquisition {
        currentCoroutineContext().ensureActive()
        dependencies.waiterScope.coroutineContext.ensureActive()
        val source = SnapshotSource(dependencies, uri)
        return acquireSource(source, phase, mode)
    }

    fun capture(uri: URI, publication: Deferred<Boolean>? = null): SnapshotSource =
        SnapshotSource(dependencies, uri, publication = publication)

    /** Only open-script outlines may borrow the legacy entry; all other queries use owned snapshots. */
    fun verifiedScriptOutline(source: SnapshotSource, phase: Int, mode: ParseMode): VerifiedScriptOutline? {
        val buffer = source.buffer ?: return null
        val effectiveMode = dependencies.modeFor(mode)
        if (effectiveMode != ParseMode.WORKSPACE || !source.isCurrent()) return null
        val request = CapturedCompilation(selectSources, source, buffer.snapshot.content, phase, effectiveMode)
        return cache.verifiedScriptOutline(request)
    }

    /** Reacquire unchanged buffers once when startup publishes a workspace or replaces the worker. */
    fun captureStartupReplacement(original: SnapshotSource, published: Boolean): SnapshotSource? {
        val fresh = capture(original.uri)
        return fresh.takeIf { original.canRetryWith(it, published) }
    }

    suspend fun acquireSource(source: SnapshotSource, phase: Int, mode: ParseMode): SnapshotAcquisition {
        currentCoroutineContext().ensureActive()
        dependencies.waiterScope.coroutineContext.ensureActive()
        if (!source.isCurrent()) return SnapshotAcquisition.Stale
        val content = try {
            source.buffer?.snapshot?.content ?: UriPathConverter.toPath(source.uri)?.let { path ->
                withContext(dependencies.ioDispatcher) {
                    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
                    if (attributes.isRegularFile) Files.readString(path) else null
                }
            }
        } catch (_: NoSuchFileException) {
            null
        } catch (error: IOException) {
            return source.unlessRetired(SnapshotAcquisition.Failure(error))
        }
        return if (content == null) {
            source.unlessRetired(SnapshotAcquisition.Missing)
        } else {
            resolve(CapturedCompilation(selectSources, source, content, phase, dependencies.modeFor(mode)))
        }
    }

    private suspend fun resolve(capture: CapturedCompilation): SnapshotAcquisition {
        currentCoroutineContext().ensureActive()
        if (!capture.isCurrent()) return checked(SnapshotAcquisition.Stale)
        val previous = cache.getOwned(capture.uri)
        if (previous != null && capture.canShare(previous.capture)) {
            val outcome = previous.outcome()
            return checked(if (capture.isCurrent()) outcome else SnapshotAcquisition.Stale)
        }
        val pending = cache.snapshotJobs.register(capture.uri, capture, capture.ticket, capture::canShare) {
            dependencies.waiterScope.async(dependencies.ioDispatcher, start = CoroutineStart.LAZY) {
                compile(capture, previous)
            }
        }
        var answer: SnapshotAcquisition? = null
        try {
            answer = awaitCurrent(capture, pending)
            return answer
        } finally {
            // After this final checked handoff the caller may use the parser, even if it is cancelled later.
            pending.identity.delivery.leave(answer is SnapshotAcquisition.Available)
        }
    }

    private suspend fun awaitCurrent(
        capture: CapturedCompilation,
        pending: PendingWork<CapturedCompilation, SnapshotAcquisition>,
    ): SnapshotAcquisition {
        // Registration may have raced the global map swap after the producer took its input ticket.
        if (!pending.identity.ticketsCurrent()) pending.retire()
        pending.deferred.start()
        val outcome = try {
            pending.awaitUnlessRetired()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!dependencies.waiterScope.isActive || (!pending.retired.isCompleted && pending.identity.isCurrent())) {
                throw cancelled
            }
            null
        }
        currentCoroutineContext().ensureActive()
        val current = capture.isCurrent() && pending.identity.isCurrent()
        return checked(if (current && outcome != null) outcome else SnapshotAcquisition.Stale)
    }

    /** Strategy and source freshness lookups can run caller code or block before an answer is delivered. */
    private suspend fun checked(answer: SnapshotAcquisition): SnapshotAcquisition {
        currentCoroutineContext().ensureActive()
        return answer
    }

    private suspend fun compile(capture: CapturedCompilation, previous: OwnedSnapshot?): SnapshotAcquisition {
        if (!capture.isCurrent()) return SnapshotAcquisition.Stale
        val result = try {
            capture.parseAfterIndex() ?: return SnapshotAcquisition.Stale
        } catch (error: IOException) {
            return failure(capture, error)
        } catch (error: CompilationFailedException) {
            return failure(capture, error)
        }
        return publish(OwnedSnapshot(capture, CompiledDocumentSnapshot(capture.content, result)), previous)
    }

    /** The worker transfers its unpublished native loader here. Published results may outlive this job. */
    private suspend fun publish(result: OwnedSnapshot, previous: OwnedSnapshot?): SnapshotAcquisition {
        val job = currentCoroutineContext().job
        val loader = result.snapshot.parseResult.compilationUnit.classLoader
        var transferred = false
        try {
            job.ensureActive()
            transferred = cache.storeSnapshot(result, previous)
            val outcome = result.outcome()
            if (!transferred && outcome is SnapshotAcquisition.Available) {
                // Another policy won the cache slot. Enrollment protects a possible delivery after this job completes.
                result.capture.delivery.hold(loader)
                transferred = true
            }
            return outcome
        } finally {
            if (!transferred) loader.close()
        }
    }

    private fun failure(capture: CapturedCompilation, error: Exception): SnapshotAcquisition =
        if (capture.isCurrent()) SnapshotAcquisition.Failure(error) else SnapshotAcquisition.Stale
}
