// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.project

import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.services.JenkinsMetadataService
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.jenkins.GlobalVariable
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.gvy.jenkins.JenkinsPluginManager
import com.github.albertocavalcante.gvy.jenkins.JenkinsWorkspaceManager
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
class JenkinsProjectStrategy(
    private val coroutineScope: CoroutineScope,
    private val workspaceFolders: () -> List<Path> = { emptyList() },
) : ProjectStrategy,
    JenkinsCapabilities {

    private val logger = KotlinLogging.logger {}

    override val id: String = "jenkins"
    override val displayName: String = "Jenkins Pipeline"

    // High priority - Jenkins detection runs before generic strategies
    @Suppress("MagicNumber") // Priority constant for strategy ordering
    override val priority: Int = 100

    // Shared across request threads and configuration updates: published atomically, read once per call.
    private val managerRef = SharedValue<JenkinsWorkspaceManager?>(null)
    private var workspaceManager: JenkinsWorkspaceManager?
        get() = managerRef.value
        set(value) = managerRef.set(value)

    private var pluginManager: JenkinsPluginManager? = null
    private var initJob: Job? = null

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
    override suspend fun initialize(workspaceRoot: Path, config: ServerConfiguration): Job? {
        logger.info { "Initializing Jenkins strategy for workspace: $workspaceRoot" }

        // Create plugin manager (shared across workspace)
        val pm = JenkinsPluginManager()
        pluginManager = pm

        // Create workspace manager (owns JenkinsContext)
        val wm = JenkinsWorkspaceManager(
            config.jenkinsConfig,
            workspaceRoot,
            pm,
            workspaceFolders = workspaceFolders(),
        )
        workspaceManager = wm

        // Load GDSL metadata synchronously (fast operation)
        runCatching { wm.loadGdslMetadata() }
            .onFailure { e ->
                rethrowIfCancellationOrError(e)
                logger.warn { "Failed to load GDSL metadata: ${e.message}" }
            }

        // Start async plugin download (slow operation)
        val metadataService = JenkinsMetadataService(pm, config.jenkinsConfig)
        initJob = coroutineScope.launch(Dispatchers.IO) {
            runCatching { metadataService.initialize() }
                .onFailure { e ->
                    rethrowIfCancellationOrError(e)
                    logger.warn { "Failed to initialize Jenkins metadata: ${e.message}" }
                }
        }

        logger.info { "Jenkins strategy initialized (async plugin download started)" }
        return initJob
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
        initJob?.join()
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
        val currentWm = workspaceManager
        if (currentWm != null) {
            workspaceManager = currentWm.updateConfiguration(config.jenkinsConfig)
            logger.info { "Updated Jenkins configuration" }
        }
    }

    override fun shutdown() {
        logger.info { "Shutting down Jenkins strategy" }
        initJob?.cancel()
        initJob = null
        workspaceManager = null
        pluginManager = null
    }
}
