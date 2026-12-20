// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.project

import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.services.JenkinsMetadataService
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.jenkins.GlobalVariable
import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.gvy.jenkins.JenkinsPluginManager
import com.github.albertocavalcante.gvy.jenkins.JenkinsWorkspaceManager
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.net.URI
import java.nio.file.Path

/**
 * Project strategy for Jenkins Pipeline workspaces.
 *
 * Encapsulates all Jenkins-specific logic including:
 * - Plugin management and metadata resolution
 * - Workspace context (Jenkinsfile detection, vars/ globals)
 * - Shared library classpath handling
 * - GDSL metadata loading
 *
 * Implements [JenkinsCapabilities] for type-safe consumer access. Consumers should
 * depend on the capability interface rather than this class directly.
 *
 * ## Initialization
 * Initialization happens in two phases:
 * 1. **Synchronous**: GDSL metadata loading (fast, blocks workspace init)
 * 2. **Asynchronous**: Plugin download and registration (slow, runs in background)
 *
 * Use [awaitInitialization] to wait for async initialization to complete.
 *
 * @param coroutineScope Scope for async operations (plugin downloads)
 * @param workspaceFolders The folders the client opened, read at [initialize]. File patterns containing `/` match
 * relative to the innermost of these and the startup workspace root that contains the file.
 */
class JenkinsProjectStrategy internal constructor(
    private val coroutineScope: CoroutineScope,
    private val workspaceFolders: () -> List<Path>,
    private val initializeMetadata: suspend (JenkinsPluginManager, JenkinsConfiguration, Path) -> Unit,
) : ProjectStrategy,
    JenkinsCapabilities {
    constructor(
        coroutineScope: CoroutineScope,
        workspaceFolders: () -> List<Path> = { emptyList() },
    ) : this(
        coroutineScope,
        workspaceFolders,
        { manager, configuration, root ->
            JenkinsMetadataService(manager, configuration, workspaceRoot = root).initialize()
        },
    )

    private val logger = KotlinLogging.logger {}

    override val id: String = "jenkins"
    override val displayName: String = "Jenkins Pipeline"

    // High priority - Jenkins detection runs before generic strategies
    @Suppress("MagicNumber") // Priority constant for strategy ordering
    override val priority: Int = 100

    // All fields that belong to a configuration are published together. The lifecycle lock serializes
    // replacement and retirement; request threads only read the current snapshot.
    private val lifecycleLock = Any()
    private val generation = SharedValue<Generation?>(null)

    private data class Generation(
        val workspaceRoot: Path,
        val folders: List<Path>,
        val configuration: JenkinsConfiguration,
        val workspaceManager: JenkinsWorkspaceManager,
        val job: Job,
        val retired: CompletableDeferred<Unit> = CompletableDeferred(),
    ) {
        fun retire() {
            retired.complete(Unit)
            job.cancel()
        }
    }

    private val workspaceManager: JenkinsWorkspaceManager?
        get() = generation.value?.workspaceManager

    /**
     * Determines if this strategy can handle the workspace.
     *
     * Returns true if Jenkins file patterns are configured, indicating
     * the workspace may contain Jenkins pipelines.
     */
    override fun canHandle(workspaceRoot: Path, config: ServerConfiguration): Boolean {
        val hasPatterns = config.jenkinsConfig.filePatterns.isNotEmpty()
        if (hasPatterns) {
            logger.debug {
                "Jenkins strategy can handle workspace $workspaceRoot (patterns: ${config.jenkinsConfig.filePatterns})"
            }
        }
        return hasPatterns
    }

    /**
     * Initializes the Jenkins strategy for the workspace.
     *
     * Creates [JenkinsWorkspaceManager] and [JenkinsPluginManager], loads GDSL metadata
     * synchronously, then starts async plugin download.
     *
     * @return Job for async plugin initialization, or null if no plugins configured
     */
    override suspend fun initialize(workspaceRoot: Path, config: ServerConfiguration): Job? =
        synchronized(lifecycleLock) {
            logger.info { "Initializing Jenkins strategy for workspace: $workspaceRoot" }
            val next = createGeneration(workspaceRoot, workspaceFolders().toList(), config.jenkinsConfig)
            generation.exchange(next)?.retire()
            next.job.start()
            logger.info { "Jenkins strategy initialized (async plugin download started)" }
            next.job
        }

    private fun createGeneration(root: Path, folders: List<Path>, configuration: JenkinsConfiguration): Generation {
        // A replaced download can finish late, but only its own manager ever receives its registrations.
        val pluginManager = JenkinsPluginManager()
        val manager = JenkinsWorkspaceManager(configuration, root, pluginManager, workspaceFolders = folders)
        manager.loadGdsl(logger)

        val job = coroutineScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            runCatching { initializeMetadata(pluginManager, configuration, root) }
                .onFailure { e ->
                    rethrowIfCancellationOrError(e)
                    logger.warn { "Failed to initialize Jenkins metadata: ${e.message}" }
                }
        }
        return Generation(root, folders, configuration, manager, job)
    }

    // ===== JenkinsCapabilities implementation =====

    override fun isJenkinsFile(uri: URI): Boolean = workspaceManager?.isJenkinsFile(uri) ?: false

    override fun isGdslFile(uri: URI): Boolean = workspaceManager?.isGdslFile(uri) ?: false

    override fun getGlobalVariables(): List<GlobalVariable> = workspaceManager?.getGlobalVariables() ?: emptyList()

    override fun getAllMetadata(uri: URI): MergedJenkinsMetadata? = workspaceManager?.getAllMetadata(uri)

    override fun reloadGdsl() {
        workspaceManager?.reloadGdslMetadata()
    }

    override suspend fun awaitInitialization() {
        while (true) {
            val current = generation.value ?: return
            // A replaced non-cooperative download must not keep callers waiting for obsolete metadata.
            select<Unit> {
                current.job.onJoin {}
                current.retired.onAwait {}
            }
            if (generation.value?.job === current.job) return
        }
    }

    // ===== ProjectStrategy implementation =====

    override fun getSourceRoots(): List<Path> = workspaceManager?.getLibrarySourceRoots() ?: emptyList()

    override fun getClasspathForFile(uri: URI, content: String, projectDependencies: List<Path>): List<Path>? =
        compileInputsFor(uri, content, projectDependencies).classpath

    override fun overridesClasspath(uri: URI): Boolean = workspaceManager?.isJenkinsFile(uri) == true

    override fun defaultStarImportsFor(uri: URI): List<String> = importsFor(workspaceManager, uri)

    // One manager read serves both parts, so a configuration swap cannot pair one manager's classpath with
    // another's imports.
    override fun compileInputsFor(uri: URI, content: String, projectDependencies: List<Path>): StrategyCompileInputs {
        val wm = workspaceManager ?: return StrategyCompileInputs(null)
        if (!wm.isJenkinsFile(uri)) return StrategyCompileInputs(null)
        return StrategyCompileInputs(wm.getClasspathForFile(uri, content, projectDependencies), importsFor(wm, uri))
    }

    private fun importsFor(wm: JenkinsWorkspaceManager?, uri: URI): List<String> =
        if (wm?.isJenkinsFile(uri) == true) JenkinsDefaultImports.STAR_IMPORTS else emptyList()

    override fun updateConfiguration(config: ServerConfiguration) {
        synchronized(lifecycleLock) {
            val current = generation.value ?: return
            val nextConfig = config.jenkinsConfig
            if (current.configuration == nextConfig) return

            val pluginSettingsChanged =
                current.configuration.pluginsFile != nextConfig.pluginsFile ||
                    current.configuration.jenkinsMetadataFile != nextConfig.jenkinsMetadataFile ||
                    current.configuration.pluginConfig != nextConfig.pluginConfig

            if (pluginSettingsChanged) {
                val next = createGeneration(current.workspaceRoot, current.folders, nextConfig)
                generation.set(next)
                current.retire()
                next.job.start()
            } else {
                val manager = current.workspaceManager.updateConfiguration(nextConfig)
                manager.loadGdsl(logger)
                generation.set(current.copy(configuration = nextConfig, workspaceManager = manager))
            }
            logger.info { "Updated Jenkins configuration" }
        }
    }

    override fun shutdown() {
        synchronized(lifecycleLock) {
            logger.info { "Shutting down Jenkins strategy" }
            generation.exchange(null)?.retire()
        }
    }
}

private fun JenkinsWorkspaceManager.loadGdsl(logger: KLogger) {
    runCatching { loadGdslMetadata() }
        .onFailure { e ->
            rethrowIfCancellationOrError(e)
            logger.warn { "Failed to load GDSL metadata: ${e.message}" }
        }
}
