// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.diagnostics

import com.github.albertocavalcante.gvy.concurrent.Counter
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.compilation.CompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.toSourceModelDiagnostic
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.services.DiagnosticsService
import com.github.albertocavalcante.gvy.gls.services.DocumentIncarnation
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.gvy.source.AnalysisGeneration
import com.github.albertocavalcante.gvy.source.DocumentVersion
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.codehaus.groovy.control.CompilationFailedException
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.services.LanguageClient
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/** Quiet period after the last edit before a debounced diagnostics run starts compiling. */
const val DEFAULT_DIAGNOSTICS_DEBOUNCE_MS = 250L

/**
 * Orchestrates diagnostic computation and publication for open documents.
 *
 * This class manages:
 * - Triggering diagnostic jobs asynchronously
 * - Cancelling stale diagnostic jobs (debouncing)
 * - Publishing diagnostics to the language client
 * - Coordinating parser diagnostics with additional diagnostic providers
 *
 * Extracted from GroovyTextDocumentService as part of god class refactoring (#951).
 */
@Suppress("LongParameterList") // Injected collaborators plus the test-overridable debounce
class DiagnosticsOrchestrator(
    private val coroutineScope: CoroutineScope,
    private val compilationService: GroovyCompilationService,
    diagnosticsService: DiagnosticsService,
    private val documentProvider: DocumentProvider,
    serverConfiguration: ServerConfiguration,
    private val client: () -> LanguageClient?,
    private val debounceMillis: Long = DEFAULT_DIAGNOSTICS_DEBOUNCE_MS,
    private val documentAnalysisSupported: () -> Boolean = { false },
    private val configurationDiskHash: (URI) -> String? = ::diskConfigurationHash,
) {
    private val logger = KotlinLogging.logger {}
    private data class Runtime(
        val configuration: ServerConfiguration,
        val service: DiagnosticsService,
        val generation: AnalysisGeneration = AnalysisGeneration.INITIAL,
    )

    private class Run(
        val uri: URI,
        val snapshot: DocumentSnapshot,
        val settings: Runtime,
        val id: Long,
        val sessionId: String?,
    ) {
        // No parent: cancelling an individual waiter must not cancel shared analysis or other waiters.
        val result = CompletableDeferred<DiagnosticsRunResult>()

        // Access under publicationLock. Until parsing returns we cannot know which files were excluded.
        private var exclusions: Set<URI> = emptySet()
        private var bound = false
        private var changedDuringCompile = false

        // A background refresh can replace the published list in one step. Never transfer
        // the previous run's completion or reuse its diagnostics as a new analysis result.
        var finalListVisible = false

        // Only the owning coroutine uses this fallback while collecting providers.
        var pendingParser: List<Diagnostic>? = null

        fun inherit(previous: Run?) {
            finalListVisible = previous != null &&
                previous.snapshot === snapshot &&
                previous.settings === settings &&
                previous.finalListVisible
            // An importer edit can keep the same dependency. bind drops closed overlays after the next parse.
            exclusions = previous?.exclusions.orEmpty()
        }

        fun changed(paths: Set<URI>, compilation: GroovyCompilationService): Boolean {
            if (uri in paths && paths.size == 1) return false
            if (!bound) changedDuringCompile = true
            if (exclusions.isEmpty()) return false
            return paths.any { it in exclusions || compilation.listedOpenSource(it) in exclusions }
        }

        fun bind(
            result: CompilationResult,
            documents: DocumentProvider,
            compilation: GroovyCompilationService,
        ): Boolean {
            val sources = result.outcome?.excludedSources.orEmpty()
            bound = true
            if (sources.isEmpty() && exclusions.isEmpty()) return false
            val inputs = sources.mapNotNullTo(mutableSetOf()) {
                it.declaration?.let { declaration -> URI.create(declaration.uri) }
            }
            // Continue following the overlay after an unsaved repair, until close restores the disk source.
            if (exclusions.isNotEmpty()) {
                documents.getAllUris().asSequence()
                    .filterNot { it == uri }
                    .map(compilation::listedOpenSource)
                    .filterTo(inputs) { it in exclusions }
            }
            exclusions = inputs
            return changedDuringCompile && inputs.isNotEmpty()
        }

        fun invalidate() {
            result.completeExceptionally(DiagnosticsRunUnavailableException("Diagnostics run $id is obsolete for $uri"))
        }
    }

    private val runs = ConcurrentHashMap<URI, Run>()
    private val runIds = Counter()

    private val publicationLock = Any()
    private val configurationOwners = ConfigurationDiagnosticOwners()
    private val ownDiagnostics = mutableMapOf<URI, List<Diagnostic>>()
    private val runtime = SharedValue(Runtime(serverConfiguration, diagnosticsService))
    private val deliveryGate = DiagnosticsDeliveryGate(
        publicationLock = publicationLock,
        documentProvider = documentProvider,
        currentGeneration = { runtime.value.generation },
    )
    private val configurationPublication =
        ConfigurationPublicationState(ownDiagnostics, configurationOwners, deliveryGate)
    private val analysisPublisher = DocumentAnalysisPublisher(deliveryGate, client, documentAnalysisSupported)

    /** Replace provider configuration and cancel work computed under the previous settings. */
    fun updateConfiguration(configuration: ServerConfiguration, service: DiagnosticsService) {
        val recipient = client()
        var pendingPublications: List<PendingPublication> = emptyList()
        var retiredJobs: List<Job> = emptyList()
        var retiredRuns: List<Run> = emptyList()
        documentProvider.withLifecycleLock {
            synchronized(publicationLock) {
                runtime.update { previous -> Runtime(configuration, service, previous.generation.next()) }
                deliveryGate.invalidateAll()
                pendingPublications = clearConfigurationNotices(
                    recipient,
                    null,
                    documentProvider,
                    runtime.value.configuration.maxNumberOfProblems,
                    configurationPublication,
                )
                retiredJobs = diagnosticJobs.values.toList()
                retiredRuns = runs.values.toList()
                runs.clear()
            }
        }
        // Completion/cancellation handlers and client I/O may reenter lifecycle operations. Run outside monitors.
        retiredRuns.forEach { it.invalidate() }
        retiredJobs.forEach { it.cancel() }
        deliveryGate.deliverAll(pendingPublications)
        refreshAll()
    }

    // Track active diagnostic jobs per URI to cancel stale ones (debouncing/throttling)
    // Internal for access by CompilationEnsurer
    internal val diagnosticJobs = ConcurrentHashMap<URI, Job>()

    /**
     * Triggers diagnostics computation for the specified URI and content.
     *
     * This method:
     * 1. Cancels any existing diagnostic job for the URI
     * 2. Compiles the document asynchronously
     * 3. Publishes parser diagnostics unless a final list is already visible for this snapshot
     * 4. Runs additional diagnostic providers (CodeNarc, custom rules, etc.)
     * 5. Publishes merged diagnostics when replacing a previous list or adding provider results
     *
     * @param uri The document URI
     * @param content The document content
     * @param debounce When true (used for didChange), wait [debounceMillis] before compiling so a burst
     *   of edits results in a single compile of the latest content. Open/save/refresh run immediately.
     */
    // The owned job records infrastructure failure; cancellation and Errors propagate.
    @Suppress("TooGenericExceptionCaught")
    fun trigger(uri: URI, content: String, debounce: Boolean = false) {
        val buffer = documentProvider.getBuffer(uri) ?: return
        val captured = buffer.snapshot.takeIf { it.content == content } ?: return
        val run = Run(uri, captured, runtime.value, runIds.increment(), buffer.incarnation.analysisSessionId)
        // Register before starting; a fast completion must not leave a completed job in the active map.
        val job = coroutineScope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext.job
            try {
                if (debounce) delay(debounceMillis)
                if (!isCurrentRun(run, currentJob)) return@launch
                computeDiagnostics(this, run, currentJob)
            } catch (cancelled: CancellationException) {
                run.invalidate()
                throw cancelled
            } catch (obsolete: DiagnosticsRunUnavailableException) {
                run.result.completeExceptionally(obsolete)
            } catch (failure: Exception) {
                run.result.completeExceptionally(failure)
                run.pendingParser?.let { publishParserDiagnostics(run, currentJob, it, defer = false) }
                logFailure(uri, failure)
            } catch (fatal: Error) {
                run.result.completeExceptionally(fatal)
                throw fatal
            } finally {
                run.pendingParser = null
                diagnosticJobs.remove(uri, currentJob)
            }
        }

        var previousJob: Job? = null
        var previousRun: Run? = null
        var registered = false
        documentProvider.withCurrentSnapshot(uri, captured) {
            synchronized(publicationLock) {
                if (runtime.value === run.settings) {
                    previousJob = diagnosticJobs.put(uri, job)
                    previousRun = runs.put(uri, run)
                    run.inherit(previousRun)
                    deliveryGate.invalidateUri(uri)
                    registered = true
                }
            }
        }
        if (!registered) {
            run.invalidate()
            job.cancel()
            return
        }
        // A lazy job may be cancelled before its body (including finally) ever executes.
        job.invokeOnCompletion { failure ->
            if (failure == null || failure is CancellationException) {
                run.invalidate()
            } else {
                run.result.completeExceptionally(failure)
            }
            diagnosticJobs.remove(uri, job)
        }

        previousRun?.invalidate()
        previousJob?.cancel()
        job.start()
    }

    private suspend fun computeDiagnostics(scope: CoroutineScope, run: Run, owner: Job) {
        val result = compileCurrent(scope, run.uri, run.snapshot, owner, run.settings)
        scope.ensureActive()
        val stale = synchronized(publicationLock) { run.bind(result, documentProvider, compilationService) }
        if (stale && isCurrentRun(run, owner)) {
            // A watcher raced the compile. Do not publish a location from the superseded unit.
            compilationService.invalidateCache(run.uri)
            trigger(run.uri, run.snapshot.content, debounce = true)
            return
        }
        val policy = run.settings.configuration.diagnosticConfig
        val parserEnabled = policy.isProviderEnabled("parser", enabledByDefault = true)
        val parserDiagnostics = (if (parserEnabled) result.diagnostics else emptyList()) +
            listOfNotNull(result.toSourceModelDiagnostic())
        val current = publishParserDiagnostics(run, owner, parserDiagnostics, defer = result.parseCompleted)
        checkCurrentRun(current) { "Parser publication is no longer current for ${run.uri}" }

        // A worker/IO exception is not completed parsing, even when parser diagnostics are disabled.
        // Keep its ordinary parser publication, but never certify it as a settled analysis result.
        check(result.parseCompleted) { "Parsing did not complete for ${run.uri}" }
        val collected = run.settings.service.collectDiagnostics(run.uri, run.snapshot.content, result)
        run.pendingParser = null
        scope.ensureActive()
        val candidates =
            configurationCandidates(documentProvider, run.uri, collected.diagnostics, configurationDiskHash)
        val allDiagnostics =
            publishFinalDiagnostics(
                run,
                owner,
                parserDiagnostics,
                collected.diagnostics,
                collected.failures,
                candidates,
            )
                ?: throw DiagnosticsRunUnavailableException("Final diagnostics are obsolete for ${run.uri}")
        val cohort = (if (parserEnabled) listOf("parser") else emptyList()) + collected.providerIds
        analysisPublisher.publish(
            DocumentAnalysisContext(run.uri, run.snapshot, run.id, run.sessionId),
            result,
            allDiagnostics,
        ) {
            runtime.value === run.settings &&
                runs[run.uri] === run &&
                owner.isActive &&
                diagnosticJobs[run.uri] === owner
        }
        run.result.complete(
            DiagnosticsRunResult(
                run.uri.toString(),
                run.snapshot.version?.value,
                run.id,
                run.settings.generation.toLong(),
                allDiagnostics.take(run.settings.configuration.maxNumberOfProblems.coerceAtLeast(0)),
                cohort,
                collected.failures,
                result.outcome,
                sourceMembershipKnown = result.sourceMembershipKnown,
                sourceVisibilityKnown = result.sourceVisibilityKnown,
                skippedProviderIds = collected.skippedProviderIds,
            ),
        )
        logger.debug { "Completed diagnostics run ${run.id} for ${run.uri}" }
    }

    private fun isCurrentRun(run: Run, owner: Job? = null): Boolean {
        var current = false
        documentProvider.withCurrentSnapshot(run.uri, run.snapshot) {
            synchronized(publicationLock) {
                current = runtime.value === run.settings && runs[run.uri] === run &&
                    (owner == null || owner.isActive && diagnosticJobs[run.uri] === owner)
            }
        }
        return current
    }

    /**
     * Waits for a terminal result retained for this exact current buffer state. Completed runs remain observable.
     * A caller's cancellation affects only its wait. Revalidate after suspension against edit/reopen/configuration.
     */
    suspend fun awaitCurrentDiagnostics(uri: URI, version: Int? = null): DiagnosticsRunResult {
        val run = runs[uri]
            ?: throw DiagnosticsRunUnavailableException("No current diagnostics run for $uri")
        checkCurrentRun(
            (version == null || run.snapshot.version == DocumentVersion.ofOrNull(version)) && isCurrentRun(run),
        ) {
            "Requested diagnostics are not current for $uri at version $version"
        }
        val result = run.result.await()
        currentCoroutineContext().ensureActive()
        checkCurrentRun(isCurrentRun(run)) {
            "Diagnostics changed while awaiting $uri"
        }
        return result
    }

    /** A shared compile may belong to another request; only a still-current waiter may retry it once. */
    private suspend fun compileCurrent(
        scope: CoroutineScope,
        uri: URI,
        captured: DocumentSnapshot,
        owner: Job,
        settings: Runtime,
    ): CompilationResult {
        try {
            return compilationService.compileAsync(scope, uri, captured.content).await()
        } catch (cancelled: CancellationException) {
            // An external owner can cancel its Deferred without cancelling this diagnostics job.
            // Own cancellation must propagate, and obsolete work must never be restarted.
            scope.ensureActive()
            if (documentProvider.getSnapshot(uri) !== captured || runtime.value !== settings ||
                diagnosticJobs[uri] !== owner
            ) {
                throw cancelled
            }
            logger.debug { "Retrying current diagnostics after shared compilation was cancelled for $uri" }
            return compilationService.compileAsync(scope, uri, captured.content).await()
        }
    }

    /**
     * Cancels and removes any running diagnostic job for the specified URI.
     *
     * @param uri The document URI
     */
    fun cancelAndRemove(uri: URI) {
        val (retiredJob, retiredRun) = synchronized(publicationLock) {
            deliveryGate.invalidateUri(uri)
            diagnosticJobs.remove(uri) to runs.remove(uri)
        }
        retiredRun?.invalidate()
        retiredJob?.cancel()
    }

    /** Close and clear the captured incarnation, with the same linearization boundary as publication. */
    fun close(uri: URI) {
        val captured = documentProvider.getIncarnation(uri) ?: return
        var recipient: LanguageClient? = null
        try {
            recipient = client()
        } finally {
            // A failing client lookup must not leave the buffer open. A reentrant reopen must survive.
            closeDocument(uri, captured, recipient)
        }
    }

    private fun closeDocument(uri: URI, captured: DocumentIncarnation, recipient: LanguageClient?) {
        var retired: Job? = null
        var retiredRun: Run? = null
        val pending = mutableListOf<PendingPublication>()
        try {
            documentProvider.removeIfCurrent(uri, captured) {
                // Lock order is document lifecycle -> publication; client I/O and cancellation stay outside both.
                synchronized(publicationLock) {
                    retired = diagnosticJobs.remove(uri)
                    retiredRun = runs.remove(uri)
                    val affected = configurationOwners.remove(uri)
                    ownDiagnostics.remove(uri)
                    val maxProblems = runtime.value.configuration.maxNumberOfProblems
                    recordCombined(recipient, uri, null, maxProblems, configurationPublication)?.let(pending::add)
                    affected.filter { it != uri }.mapNotNullTo(pending) { other ->
                        recordCombined(
                            recipient,
                            other,
                            documentProvider.getSnapshot(other),
                            maxProblems,
                            configurationPublication,
                        )
                    }
                }
            }
            deliveryGate.deliverAll(pending)
        } finally {
            retiredRun?.invalidate()
            retired?.cancel()
        }
    }

    /**
     * Refreshes diagnostics for all open documents.
     *
     * Refresh all open documents on configuration changes. For source events, refresh only importers
     * that excluded a changed dependency, and flag unfinished runs before they can publish stale locations.
     */
    fun refreshAll(changedSources: Set<URI>? = null, debounce: Boolean = false) {
        if (changedSources == null) {
            documentProvider.snapshot().forEach { (uri, content) -> trigger(uri, content) }
            return
        }
        val affected =
            synchronized(publicationLock) { runs.values.filter { it.changed(changedSources, compilationService) } }
        affected.forEach { run ->
            if (isCurrentRun(run)) {
                compilationService.invalidateCache(run.uri)
                trigger(run.uri, run.snapshot.content, debounce)
            }
        }
    }

    /**
     * Waits for any ongoing diagnostics job for the given URI to complete.
     *
     * This is useful for testing to ensure compilation is done before making assertions.
     *
     * @param uri The document URI
     */
    suspend fun awaitDiagnostics(uri: URI) {
        diagnosticJobs[uri]?.join()
    }

    private fun publishParserDiagnostics(
        run: Run,
        owner: Job,
        diagnostics: List<Diagnostic>,
        defer: Boolean,
    ): Boolean {
        // Resolving the client can reenter change/close/configuration handling. Validate afterward.
        val recipient = client() ?: return false
        var current = false
        var pending: PendingPublication? = null
        documentProvider.withCurrentSnapshot(run.uri, run.snapshot) {
            synchronized(publicationLock) {
                if (runtime.value !== run.settings || runs[run.uri] !== run) return@synchronized
                if (!owner.isActive || diagnosticJobs[run.uri] !== owner) return@synchronized
                current = true
                // Index completion can refresh an unchanged buffer. Do not erase provider
                // warnings during collection, but keep a fallback if collection fails.
                if (defer && run.finalListVisible) {
                    run.pendingParser = diagnostics
                    return@synchronized
                }
                run.finalListVisible = false
                ownDiagnostics[run.uri] = diagnostics
                pending = recordCombined(
                    recipient,
                    run.uri,
                    run.snapshot,
                    run.settings.configuration.maxNumberOfProblems,
                    configurationPublication,
                )?.copy(expectedGeneration = run.settings.generation)
            }
        }
        pending?.let(deliveryGate::deliver)
        return current
    }

    private fun publishFinalDiagnostics(
        run: Run,
        owner: Job,
        parserDiagnostics: List<Diagnostic>,
        providerDiagnostics: List<Diagnostic>,
        failures: List<com.github.albertocavalcante.gvy.gls.services.DiagnosticProviderFailure>,
        candidates: List<ConfigurationCandidate>,
    ): List<Diagnostic>? {
        val recipient = client() ?: return null
        if (documentProvider.getSnapshot(run.uri) !== run.snapshot) return null
        val closedDiskHashes = hashClosedConfigurationCandidates(candidates, configurationDiskHash)
        var published: List<Diagnostic>? = null
        val pending = mutableListOf<PendingPublication>()
        documentProvider.withCurrentSnapshot(run.uri, run.snapshot) {
            // The lifecycle lock covers the source and every open configuration. Closed configuration disk
            // hashing already ran before entering the lock; a watched-file event invalidates this run's
            // runtime generation.
            val valid = currentConfigurationCandidates(documentProvider, candidates, closedDiskHashes)
            val filtered = filterConfigurationDiagnostics(providerDiagnostics, valid)
            val presented = consolidateProviderFailures(filtered, failures)
            val all = parserDiagnostics + presented
            synchronized(publicationLock) {
                if (runtime.value !== run.settings || runs[run.uri] !== run) return@synchronized
                if (!owner.isActive || diagnosticJobs[run.uri] !== owner) return@synchronized
                ownDiagnostics[run.uri] = all
                val maxProblems = run.settings.configuration.maxNumberOfProblems
                if (run.finalListVisible || presented.isNotEmpty()) {
                    recordCombined(recipient, run.uri, run.snapshot, maxProblems, configurationPublication)
                        ?.copy(expectedGeneration = run.settings.generation)
                        ?.let(pending::add)
                }
                run.finalListVisible = true
                val contributions = valid.filter { it.uri != run.uri }.groupBy({ it.uri }, { it.diagnostic })
                val affected = configurationOwners.replace(run.uri, contributions)
                affected.filter { it != run.uri }.mapNotNullTo(pending) { other ->
                    recordCombined(
                        recipient,
                        other,
                        documentProvider.getSnapshot(other),
                        maxProblems,
                        configurationPublication,
                    )?.copy(expectedGeneration = run.settings.generation)
                }
                published = all
            }
        }
        deliveryGate.deliverAll(pending)
        return published
    }

    /** Drop ranges for an edited configuration before any later source run can republish them. */
    fun documentChanged(uri: URI) {
        val recipient = client()
        var pending: List<PendingPublication> = emptyList()
        documentProvider.withLifecycleLock {
            synchronized(publicationLock) {
                pending = clearConfigurationNotices(
                    recipient,
                    uri,
                    documentProvider,
                    runtime.value.configuration.maxNumberOfProblems,
                    configurationPublication,
                )
            }
        }
        deliveryGate.deliverAll(pending)
    }

    /** Refresh invalidates both source runs and their configuration contributions. */
    fun invalidateWorkspaceConfiguration() {
        val recipient = client()
        var pending: List<PendingPublication> = emptyList()
        var jobs: List<Job> = emptyList()
        var retiredRuns: List<Run> = emptyList()
        documentProvider.withLifecycleLock {
            synchronized(publicationLock) {
                runtime.update { previous -> previous.copy(generation = previous.generation.next()) }
                deliveryGate.invalidateAll()
                pending = clearConfigurationNotices(
                    recipient,
                    null,
                    documentProvider,
                    runtime.value.configuration.maxNumberOfProblems,
                    configurationPublication,
                )
                jobs = diagnosticJobs.values.toList()
                retiredRuns = runs.values.toList()
                runs.clear()
            }
        }
        retiredRuns.forEach { it.invalidate() }
        jobs.forEach { it.cancel() }
        deliveryGate.deliverAll(pending)
    }

    /**
     * Internal method for testing: Get the diagnostic job for a URI.
     * This should only be used in tests to verify job state.
     *
     * @param uri The document URI
     * @return The diagnostic job, or null if no job exists
     */
    internal fun getDiagnosticJob(uri: URI): Job? = diagnosticJobs[uri]

    /**
     * Get the concurrent hash map of diagnostic jobs.
     * This is used by CompilationEnsurer to coordinate compilation with diagnostic jobs.
     *
     * @return The diagnostic jobs map
     */
    internal fun getDiagnosticJobsMap(): ConcurrentHashMap<URI, Job> = diagnosticJobs
}

private val diagnosticsFailureLogger = KotlinLogging.logger {}

private fun logFailure(uri: URI, failure: Exception) {
    when (failure) {
        is CompilationFailedException -> diagnosticsFailureLogger.error(failure) { "Compilation failed for: $uri" }
        is IllegalArgumentException -> diagnosticsFailureLogger.error(failure) { "Invalid arguments for: $uri" }
        is IOException -> diagnosticsFailureLogger.error(failure) { "I/O error for: $uri" }
        else -> diagnosticsFailureLogger.error(failure) { "Unexpected error during diagnostics for: $uri" }
    }
}

private inline fun checkCurrentRun(current: Boolean, message: () -> String) {
    if (!current) throw DiagnosticsRunUnavailableException(message())
}
