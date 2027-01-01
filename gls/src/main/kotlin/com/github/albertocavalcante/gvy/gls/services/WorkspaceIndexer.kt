// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.gls.compilation.ColdIndexGate
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.MAX_INTERACTIVE_SOURCES
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.config.StartupBudget
import com.github.albertocavalcante.gvy.gls.progress.ProgressReporter
import com.github.albertocavalcante.gvy.gls.telemetry.PhaseRun
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhase
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhaseRecorder
import com.github.albertocavalcante.gvy.gls.telemetry.measure
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.services.LanguageClient

private const val PERCENTAGE_MULTIPLIER = 100
private const val STATUS_UPDATE_INTERVAL_MS = 100L

/**
 * Handles workspace indexing operations for project startup.
 *
 * This class manages the background indexing of workspace source files,
 * providing progress updates and coordinating with strategy initialization.
 */
internal class WorkspaceIndexer(
    private val compilationService: GroovyCompilationService,
    private val coroutineScope: CoroutineScope,
    private val indexingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val startupPhases: StartupPhaseRecorder,
    private val awaitActiveEditors: suspend () -> Unit = {},
) {
    private val logger = KotlinLogging.logger {}
    private val tooLargeNotified = OnceFlag()
    private val runLock = Any()
    private var currentGeneration = 0L
    private var activeJob: Job? = null

    internal val hasActiveRun: Boolean
        get() = synchronized(runLock) { activeJob != null }

    /**
     * Cancels any active indexing run and suppresses subsequent status updates from it.
     */
    internal fun cancel() {
        val previousJob = synchronized(runLock) {
            currentGeneration++
            activeJob.also { activeJob = null }
        }
        previousJob?.cancel()
    }

    /**
     * Starts workspace indexing in the background, cancelling any superseded run.
     *
     * @param client The LSP client for workspace notifications.
     * @param onStatusUpdate Callback for status updates.
     * @param strategyInitJobs Jobs representing async strategy initialization.
     * @param config Server configuration; its `maxWorkspaceFiles` limit gates the eager workspace compile.
     * @param supportsWorkDoneProgress Whether the client declared support for work-done progress.
     */
    fun startIndexing(
        client: LanguageClient?,
        onStatusUpdate: StatusUpdateCallback,
        strategyInitJobs: List<Job>,
        config: ServerConfiguration,
        supportsWorkDoneProgress: Boolean = false,
    ) = startIndexing(client, onStatusUpdate, strategyInitJobs, config, IndexOptions(supportsWorkDoneProgress))

    internal data class IndexOptions(
        val supportsWorkDoneProgress: Boolean = false,
        val coldIndex: ColdIndexGate.Index? = null,
        val refreshOpenDocuments: () -> Unit = {},
    )

    internal fun startIndexing(
        client: LanguageClient?,
        onStatusUpdate: StatusUpdateCallback,
        strategyInitJobs: List<Job>,
        config: ServerConfiguration,
        options: IndexOptions,
    ) {
        val generation = claimRunGeneration()
        val statusUpdate = guardedStatusUpdate(generation, onStatusUpdate)
        val coldIndex = options.coldIndex
        val sourceUris = compilationService.workspaceManager.getWorkspaceSourceUris()
        if (!isCurrentRun(generation)) {
            coldIndex?.finish()
            return
        }
        if (sourceUris.isEmpty()) {
            coldIndex?.finish()
            startupPhases.skip(listOf(StartupPhase.WORKSPACE_INDEX, StartupPhase.WORKSPACE_COMPILE))
            handleEmptyWorkspace(generation, strategyInitJobs, statusUpdate)
            return
        }

        val total = sourceUris.size
        logger.info { "Starting workspace indexing: $total files" }
        statusUpdate(Health.Ok, false, "Indexing $total files...", 0, total, null, null)

        if (!isCurrentRun(generation)) {
            coldIndex?.finish()
            return
        }

        val indexingProgressReporter = ProgressReporter(client, options.supportsWorkDoneProgress)
        indexingProgressReporter.startDependencyResolution(
            title = "Indexing workspace",
            initialMessage = "Indexing $total Groovy files...",
        )

        launchRun(
            generation = generation,
            onCompletion = {
                indexingProgressReporter.cancel()
                coldIndex?.finish()
            },
        ) {
            runCatching {
                startupPhases.measure(StartupPhase.WORKSPACE_INDEX) {
                    performIndexing(generation, sourceUris, total, indexingProgressReporter, statusUpdate)
                }
                coldIndex?.finish()
                ensureActive()
                // Large workspaces can publish diagnostics before a differently named class is indexed.
                if (total > MAX_INTERACTIVE_SOURCES) options.refreshOpenDocuments()
                performCompilation(total, config, client, statusUpdate)
                strategyInitJobs.forEach { it.join() }
                ensureActive()
                logger.info { "Startup summary: ${startupPhases.formatSummary()}" }
                statusUpdate(Health.Ok, true, "Ready", total, total, null, null)
            }.onFailure { throwable ->
                handleIndexingFailure(generation, throwable, indexingProgressReporter, statusUpdate)
            }
        }
    }

    private fun claimRunGeneration(): Long {
        val generation: Long
        val previousJob: Job?
        synchronized(runLock) {
            generation = ++currentGeneration
            previousJob = activeJob
            activeJob = null
        }
        previousJob?.cancel()
        return generation
    }

    private fun isCurrentRun(generation: Long): Boolean = synchronized(runLock) {
        currentGeneration == generation
    }

    private fun guardedStatusUpdate(generation: Long, onStatusUpdate: StatusUpdateCallback): StatusUpdateCallback =
        { health, quiescent, message, filesIndexed, filesTotal, errorCode, errorDetails ->
            if (isCurrentRun(generation)) {
                onStatusUpdate(health, quiescent, message, filesIndexed, filesTotal, errorCode, errorDetails)
            }
        }

    private fun launchRun(generation: Long, onCompletion: () -> Unit = {}, block: suspend CoroutineScope.() -> Unit) {
        val job = coroutineScope.launch(indexingDispatcher, start = CoroutineStart.LAZY, block = block)
        job.invokeOnCompletion {
            synchronized(runLock) {
                if (activeJob === job) {
                    activeJob = null
                }
            }
            onCompletion()
        }
        val installed = synchronized(runLock) {
            if (currentGeneration != generation || job.isCompleted) {
                false
            } else {
                activeJob = job
                true
            }
        }
        if (!installed) {
            job.cancel()
            return
        }
        job.start()
    }

    private fun handleEmptyWorkspace(
        generation: Long,
        strategyInitJobs: List<Job>,
        onStatusUpdate: StatusUpdateCallback,
    ) {
        logger.debug { "No workspace sources to index" }
        launchRun(generation = generation) {
            strategyInitJobs.forEach { it.join() }
            ensureActive()
            logger.info { "Startup summary: ${startupPhases.formatSummary()}" }
            onStatusUpdate(Health.Ok, true, "Ready", null, null, null, null)
        }
    }

    private suspend fun performIndexing(
        generation: Long,
        sourceUris: List<java.net.URI>,
        total: Int,
        progressReporter: ProgressReporter,
        onStatusUpdate: StatusUpdateCallback,
    ) {
        // A plain local: indexAllWorkspaceSources calls back from this coroutine, one call after another, with counts
        // that only grow, so every report below is in order and the last one is the final count.
        var lastStatusUpdate = System.currentTimeMillis()
        compilationService.indexAllWorkspaceSources(sourceUris) { indexed, totalFiles ->
            if (!isCurrentRun(generation)) return@indexAllWorkspaceSources
            val percentage = if (totalFiles > 0) (indexed * PERCENTAGE_MULTIPLIER / totalFiles) else 0
            progressReporter.updateProgress("Indexed $indexed/$totalFiles files", percentage)
            val now = System.currentTimeMillis()
            if (now - lastStatusUpdate >= STATUS_UPDATE_INTERVAL_MS || indexed == totalFiles) {
                onStatusUpdate(Health.Ok, false, "Indexing $indexed/$totalFiles files", indexed, totalFiles, null, null)
                lastStatusUpdate = now
            }
        }
        currentCoroutineContext().ensureActive()
        if (!isCurrentRun(generation)) {
            throw CancellationException("Workspace indexing run was superseded")
        }
        progressReporter.complete("✅ Indexed $total files")
        logger.info { "Workspace indexing complete: $total files" }
    }

    private suspend fun performCompilation(
        total: Int,
        config: ServerConfiguration,
        client: LanguageClient?,
        onStatusUpdate: StatusUpdateCallback,
    ) {
        if (config.isWorkspaceTooLarge(total)) {
            startupPhases.skip(listOf(StartupPhase.WORKSPACE_COMPILE))
            skipCompilationForLargeWorkspace(total, config.maxWorkspaceFiles, client)
            return
        }
        val budget = StartupBudget(config.maxWorkspaceFiles)
        var phase: PhaseRun? = null
        val compilationResult = runCatching {
            awaitActiveEditors()
            val result = compilationService.getWorkspaceCompiler().compileStartup(budget) {
                phase = startupPhases.begin(StartupPhase.WORKSPACE_COMPILE)
                onStatusUpdate(Health.Ok, false, "Compiling workspace...", null, null, null, null)
            }
            phase?.complete()
            result
        }.onFailure { error ->
            val run = phase ?: startupPhases.begin(StartupPhase.WORKSPACE_COMPILE)
            if (error is CancellationException) run?.cancel() else run?.fail()
        }.getOrThrow()
        if (compilationResult == null) {
            startupPhases.skip(listOf(StartupPhase.WORKSPACE_COMPILE))
            logger.info {
                "Skipping eager workspace compilation: exceeded ${budget.maxFiles} files or " +
                    "${budget.maxEntries} inputs " +
                    "(groovy.compilation.maxWorkspaceFiles); files remain indexed and compile when opened."
            }
            return
        }
        logger.info {
            "Workspace compilation complete: ${compilationResult.compiled.size} files, " +
                "${compilationResult.errors.size} errors"
        }
        if (!compilationResult.success) {
            logger.warn { "Workspace compilation had errors, but proceeding with partial results" }
        }
    }

    private fun skipCompilationForLargeWorkspace(total: Int, limit: Int, client: LanguageClient?) {
        logger.warn {
            "Workspace has $total files, over the limit of $limit " +
                "(groovy.compilation.maxWorkspaceFiles); skipping eager workspace compilation. " +
                "Files are still compiled when opened."
        }
        if (client != null && tooLargeNotified.trySet()) {
            client.showMessage(
                MessageParams().apply {
                    type = MessageType.Info
                    message = "Workspace has $total files, over the limit of $limit, so the whole workspace " +
                        "is not compiled up front; files are compiled when opened. " +
                        "To raise the limit, change groovy.compilation.maxWorkspaceFiles and restart the " +
                        "server (or reload the window); the limit is read once at startup."
                },
            )
        }
    }

    private fun handleIndexingFailure(
        generation: Long,
        throwable: Throwable,
        progressReporter: ProgressReporter,
        onStatusUpdate: StatusUpdateCallback,
    ) {
        if (throwable is CancellationException) {
            // End the client's work-done progress first, or its indicator stays open; then stay cancelled (#1311)
            progressReporter.cancel()
            throw throwable
        }
        if (!isCurrentRun(generation)) {
            progressReporter.cancel()
            rethrowIfCancellationOrError(throwable)
            return
        }
        // Compile cannot follow a failed index, whether the failure is handled below or an Error escapes
        startupPhases.skip(listOf(StartupPhase.WORKSPACE_COMPILE))
        rethrowIfCancellationOrError(throwable)
        logger.error(throwable) { "Workspace indexing failed" }
        progressReporter.completeWithError("Failed to index workspace: ${throwable.message}")
        onStatusUpdate(Health.Warning, true, "Indexing failed: ${throwable.message}", null, null, null, null)
    }
}
