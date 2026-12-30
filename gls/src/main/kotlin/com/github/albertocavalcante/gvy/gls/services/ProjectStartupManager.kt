// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.build.BuildTool
import com.github.albertocavalcante.gvy.build.BuildToolManager
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ExecutionGate
import com.github.albertocavalcante.gvy.build.ResolutionCodes
import com.github.albertocavalcante.gvy.build.ResolutionFailureDetail
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import com.github.albertocavalcante.gvy.build.gradle.GradleBuildTool
import com.github.albertocavalcante.gvy.build.gradle.GradleConnectionPool
import com.github.albertocavalcante.gvy.build.gradle.GradleDaemonSettings
import com.github.albertocavalcante.gvy.build.gradle.GradleScopedDependencyProducer
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.compilation.ClasspathRestamper
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.LogLevelConfigurator
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.engine.config.EngineConfiguration
import com.github.albertocavalcante.gvy.gls.gradle.DependencyManager
import com.github.albertocavalcante.gvy.gls.gradle.GradleTargetObserver
import com.github.albertocavalcante.gvy.gls.gradle.ResolutionCallbacks
import com.github.albertocavalcante.gvy.gls.gradle.WORKSPACE_NOT_TRUSTED
import com.github.albertocavalcante.gvy.gls.progress.ProgressReporter
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import com.github.albertocavalcante.gvy.gls.telemetry.PhaseRun
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhase
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhaseRecorder
import com.github.albertocavalcante.gvy.gls.telemetry.measure
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionResolver
import com.github.albertocavalcante.gvy.gls.worker.WorkerFeature
import com.github.albertocavalcante.gvy.gls.worker.WorkerRouter
import com.github.albertocavalcante.gvy.gls.worker.WorkerRouterFactory
import com.github.albertocavalcante.gvy.gls.worker.defaultWorkerDescriptors
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions
import org.eclipse.lsp4j.FileSystemWatcher
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.WatchKind
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageClient
import java.net.URI
import java.nio.file.FileSystemNotFoundException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths

private const val POLLING_INTERVAL_MS = 100L
private const val MILLIS_PER_SECOND = 1000L

/**
 * Whether a dependency wait should poll again. A build-file refresh can publish NOT_STARTED for a moment before its
 * successor attempt publishes IN_PROGRESS, so NOT_STARTED ends the wait only when two polls in a row see it.
 */
private fun keepWaiting(state: DependencyManager.State, previous: DependencyManager.State?): Boolean = when (state) {
    DependencyManager.State.IN_PROGRESS -> true
    DependencyManager.State.NOT_STARTED -> previous != DependencyManager.State.NOT_STARTED
    DependencyManager.State.COMPLETED, DependencyManager.State.FAILED -> false
}

/**
 * Polls [publication] until it is terminal, has stayed NOT_STARTED for two polls, or [timeoutMillis] passed. Returns
 * the terminal status, or null otherwise. [sleep] propagates interruption as [Thread.sleep] does.
 */
internal fun awaitTerminalStatus(
    timeoutMillis: Long,
    publication: () -> DependencyManager.Publication?,
    clock: () -> Long = { System.currentTimeMillis() },
    sleep: (Long) -> Unit = { Thread.sleep(it) },
): ResolutionStatus? {
    val deadline = clock() + timeoutMillis
    var current = publication()
    var previous: DependencyManager.State? = null
    while (current != null && keepWaiting(current.state, previous) && clock() < deadline) {
        sleep(POLLING_INTERVAL_MS)
        previous = current.state
        current = publication()
    }
    // Non-null only for COMPLETED or FAILED.
    return current?.status
}

/**
 * Callback type for status updates.
 * Parameters: health, quiescent, message, filesIndexed, filesTotal, errorCode, errorDetails
 */
typealias StatusUpdateCallback = (Health, Boolean, String?, Int?, Int?, String?, ErrorDetails?) -> Unit

/**
 * Manages project startup lifecycle: dependency resolution, file watching, and indexing.
 * De-clutters the main LanguageServer class.
 */
@Suppress("LongParameterList") // defaulted lifecycle collaborators and a shared configuration-notice callback
class ProjectStartupManager(
    private val compilationService: GroovyCompilationService,
    private val availableBuildTools: List<BuildTool>,
    private val coroutineScope: CoroutineScope,
    private val strategyRegistry: ProjectStrategyRegistry,
    private val workerRouter: WorkerRouter = WorkerRouter(defaultWorkerDescriptors()),
    private val indexingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Re-stamps classpath entries between observations (#1364); its watched directories follow each model. */
    private val classpathRestamper: ClasspathRestamper? = null,
    /** Shared with live configuration intake when this manager belongs to a language server. */
    private val reportEngineSetting: (String?) -> Unit = CoreEngineDeprecation()::report,
    /** Records when each startup phase begins and ends, for `groovy/serverStats`. */
    private val startupPhases: StartupPhaseRecorder = StartupPhaseRecorder(),
    /** Whether the session may execute the workspace's build; read at every attempt, so it can change at runtime. */
    private val authority: ExecutionAuthoritySource = ExecutionAuthoritySource.UNCONFIGURED,
) {
    private val logger = KotlinLogging.logger {}
    private val groovyVersionResolver = GroovyVersionResolver()
    private val jdkValidator = JdkValidator
    private val workspaceIndexer =
        WorkspaceIndexer(compilationService, coroutineScope, indexingDispatcher, startupPhases) {
            compilationService.awaitActiveEditorCompilations()
        }

    private val buildToolManagerRef = SharedValue<BuildToolManager?>(null)
    var buildToolManager: BuildToolManager?
        get() = buildToolManagerRef.value
        private set(value) {
            buildToolManagerRef.set(value)
        }

    private val dependencyManagerRef = SharedValue<DependencyManager?>(null)
    var dependencyManager: DependencyManager?
        get() = dependencyManagerRef.value
        private set(value) {
            dependencyManagerRef.set(value)
        }

    private val strategyInitJobsRef = SharedValue<List<Job>>(emptyList())
    private var strategyInitJobs: List<Job>
        get() = strategyInitJobsRef.value
        set(value) {
            strategyInitJobsRef.set(value)
        }

    /** What the first resolution was started with, so [reimport] can start another for the same workspace. */
    private class ResolutionStart(
        val workspaceRoot: Path,
        val config: ServerConfiguration,
        val client: LanguageClient?,
        val supportsWorkDoneProgress: Boolean,
        val textDocumentServiceRefresh: () -> Unit,
        val onStatusUpdate: StatusUpdateCallback,
    )

    private val resolutionStart = SharedValue<ResolutionStart?>(null)

    /** Build-tool notices already shown, so that a re-resolution does not repeat them. */
    private val shownNotices = ShownNotices()

    private val sourceRootWatchers = SourceRootWatcherRegistrar()
    private val classpathDirectoryWatchers = SourceRootWatcherRegistrar(
        idPrefix = CLASSPATH_DIRECTORY_WATCHERS,
        watchKinds = WatchKind.Create + WatchKind.Change + WatchKind.Delete,
        description = "classpath directories",
    )

    /**
     * Registers file watchers if the client supports it.
     */
    fun registerFileWatchers(client: LanguageClient?, capabilities: ClientCapabilities?) {
        sourceRootWatchers.attach(client, capabilities)
        if (classpathRestamper != null) classpathDirectoryWatchers.attach(client, capabilities)
        val supportsDynamicRegistration = capabilities
            ?.workspace
            ?.didChangeWatchedFiles
            ?.dynamicRegistration == true

        if (!supportsDynamicRegistration) {
            logger.info { "Client does not support dynamic file watcher registration - relying on client defaults" }
            return
        }

        if (client == null) {
            logger.warn { "No client connected - cannot register file watchers" }
            return
        }

        val allWatchKinds = WatchKind.Create + WatchKind.Change + WatchKind.Delete
        val watchers = createFileSystemWatchers(allWatchKinds)
        val registrationOptions = DidChangeWatchedFilesRegistrationOptions(watchers)
        val registration = Registration(
            "groovy-lsp-file-watchers",
            "workspace/didChangeWatchedFiles",
            registrationOptions,
        )

        client.registerCapability(RegistrationParams(listOf(registration)))
            .thenAccept { logger.info { "Successfully registered ${watchers.size} file watchers" } }
            .exceptionally { error ->
                logger.warn { "Failed to register file watchers: ${error.message}" }
                null
            }
    }

    private fun createFileSystemWatchers(allWatchKinds: Int): List<FileSystemWatcher> = listOf(
        FileSystemWatcher(Either.forLeft("**/.codenarc"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/codenarc.xml"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/codenarc.groovy"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/codenarc.properties"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/*.gdsl"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/build.gradle"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/build.gradle.kts"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/settings.gradle"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/settings.gradle.kts"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/pom.xml"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/gradle.properties"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/gradle/libs.versions.toml"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/gradle/wrapper/gradle-wrapper.properties"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/*.gradle.kts"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/*.groovy"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/*.java"), allWatchKinds),
        // The rename guard's workspace walk also reads these; watching them refreshes it sooner.
        FileSystemWatcher(Either.forLeft("**/*.gvy"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/*.gy"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/*.gsh"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/*.gradle"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/Jenkinsfile"), allWatchKinds),
        FileSystemWatcher(Either.forLeft("**/*.jenkinsfile"), allWatchKinds),
    )

    /**
     * Starts async dependency resolution and subsequent indexing.
     *
     * @param onStatusUpdate Callback for status notifications (follows rust-analyzer pattern)
     */
    @Suppress("TooGenericExceptionCaught")
    fun startAsyncDependencyResolution(
        client: LanguageClient?,
        initParams: InitializeParams?,
        initOptionsMap: Map<String, Any>?,
        textDocumentServiceRefresh: () -> Unit,
        onStatusUpdate: StatusUpdateCallback = { _, _, _, _, _, _, _ -> },
    ) {
        val config = ServerConfiguration.fromMap(initOptionsMap)

        // Apply log level from client settings
        LogLevelConfigurator.apply(config.logLevel)
        reportEngineSetting(initOptionsMap?.get("groovy.languageServer.engine") as? String)

        // Apply engine configuration
        compilationService.updateEngineConfiguration(EngineConfiguration(type = config.parserEngine))
        compilationService.updateCompilationCacheLimit(config.compilationCacheMaxEntries)

        if (initParams == null) {
            logger.warn { "No saved initialization parameters - skipping dependency resolution" }
            skipPhasesFrom(StartupPhase.WORKSPACE_SETUP)
            selectGroovyRuntime(config, emptyList())
            onStatusUpdate(Health.Ok, true, "Ready (no workspace)", null, null, null, null)
            return
        }

        val workspaceRoot = getWorkspaceRoot(initParams) ?: run {
            logger.info { "No workspace root found - running in light mode without dependencies" }
            skipPhasesFrom(StartupPhase.WORKSPACE_SETUP)
            selectGroovyRuntime(config, emptyList())
            onStatusUpdate(Health.Ok, true, "Ready (light mode)", null, null, null, null)
            return
        }

        logger.info { "Starting background dependency resolution for: $workspaceRoot" }
        logger.info {
            "Client connection status: ${if (client != null) "connected" else "NULL - notifications will not be sent"}"
        }

        announceResolution(client, onStatusUpdate)

        val progressReporter = ProgressReporter(client, initParams.capabilities?.window?.workDoneProgress == true)
        startupPhases.measure(StartupPhase.WORKSPACE_SETUP) { initializeWorkspaces(workspaceRoot, config) }

        // Pre-flight: Check JDK requirements BEFORE dependency resolution
        val jdkValidation = jdkValidator.performPreflightCheck(workspaceRoot, client, onStatusUpdate)
        if (jdkValidation == PreflightResult.Abort) {
            logger.info { "Aborting dependency resolution due to JDK incompatibility" }
            skipPhasesFrom(StartupPhase.DEPENDENCIES_RESOLVE)
            return
        }

        val dependencyManager = setupDependencyManager(config)
        resolutionStart.set(
            ResolutionStart(
                workspaceRoot,
                config,
                client,
                progressReporter.supportsWorkDoneProgress,
                textDocumentServiceRefresh,
                onStatusUpdate,
            ),
        )

        val context = CompletionCallbackContext(
            workspaceRoot = workspaceRoot,
            config = config,
            textDocumentServiceRefresh = textDocumentServiceRefresh,
            progressReporter = progressReporter,
            client = client,
            onStatusUpdate = onStatusUpdate,
            dependencyPhase = startupPhases.begin(StartupPhase.DEPENDENCIES_RESOLVE),
        )

        // Begin before resolution starts. Its callbacks run on other threads and can finish at once (no build tool);
        // the reporter drops an end that comes before its begin, so a later begin would stay open in the client.
        // Starting the attempt publishes the active reporter to those callbacks, which the manager serializes.
        progressReporter.startDependencyResolution()
        dependencyManager.startAsyncResolution(
            workspaceRoot = workspaceRoot,
            callbacks = createResolutionCallbacks(context),
        )
    }

    /**
     * Starts a fresh dependency resolution for the workspace of the first start, after the session's authority
     * changed: it cancels an attempt in flight and its watcher, and the new attempt reads the authority again. Does
     * nothing when no resolution was started. It only starts the attempt, so it does not wait for the build.
     */
    fun reimport() {
        val start = resolutionStart.value ?: return
        val manager = dependencyManager ?: return
        manager.reset()
        val liveConfig = compilationService.serverConfiguration
        val context = CompletionCallbackContext(
            workspaceRoot = start.workspaceRoot,
            config = liveConfig,
            textDocumentServiceRefresh = start.textDocumentServiceRefresh,
            progressReporter = ProgressReporter(start.client, start.supportsWorkDoneProgress),
            client = start.client,
            onStatusUpdate = start.onStatusUpdate,
            // The first start began the phase; a later begin would not record anything.
            dependencyPhase = null,
        )
        start.onStatusUpdate(Health.Ok, false, "Resolving build dependencies...", null, null, null, null)
        context.progressReporter.startDependencyResolution()
        manager.startAsyncResolution(start.workspaceRoot, createResolutionCallbacks(context))
    }

    private fun createResolutionCallbacks(context: CompletionCallbackContext) = ResolutionCallbacks(
        onProgress = createProgressCallback(context.progressReporter, context.client, context.onStatusUpdate),
        onComplete = createCompletionCallback(context),
        onError = createErrorCallback(context),
        // Stopped with no completion or failure (shutdown, scope cancellation, an Error): end the progress and the
        // phase. Both do nothing once ended, as onCancelled must allow.
        onCancelled = {
            context.dependencyPhase?.cancel()
            context.progressReporter.cancel()
        },
    )

    /** Marks [first] and every phase after it as skipped; the phases run in [StartupPhase] order. */
    private fun skipPhasesFrom(first: StartupPhase) {
        startupPhases.skip(StartupPhase.entries.drop(first.ordinal))
    }

    /** Tells the client that dependency resolution is starting: a status update and, when connected, a message. */
    private fun announceResolution(client: LanguageClient?, onStatusUpdate: StatusUpdateCallback) {
        onStatusUpdate(Health.Ok, false, "Resolving build dependencies...", null, null, null, null)

        if (client != null) {
            logger.info { "Sending 'Resolving build dependencies' notification to client" }
            client.showMessage(
                MessageParams().apply {
                    type = MessageType.Info
                    message = "Resolving build dependencies..."
                },
            )
        } else {
            logger.warn { "Cannot send showMessage - client is null" }
        }
    }

    private fun initializeWorkspaces(workspaceRoot: Path, config: ServerConfiguration) {
        compilationService.initializeWorkspace(workspaceRoot)
        sourceRootWatchers.sync(compilationService.workspaceManager.getSourceRoots(), workspaceRoot)

        // Set strategy registry on workspace manager
        compilationService.workspaceManager.setStrategyRegistry(strategyRegistry)

        // Select project strategies
        val activeStrategies = strategyRegistry.selectStrategies(workspaceRoot, config)
        logger.info { "Active project strategies: ${activeStrategies.map { it.id }}" }

        // Initialize strategies synchronously on the calling thread.
        // Strategy.initialize() performs synchronous setup (e.g., GDSL loading) and returns
        // a Job for async work (e.g., plugin downloads).
        // Using runBlocking here is intentional - we need the synchronous parts to complete
        // before returning, while async jobs are collected for later awaiting.
        @Suppress("RunBlockingInProduction")
        strategyInitJobs = kotlinx.coroutines.runBlocking {
            activeStrategies.mapNotNull { strategy ->
                runCatching {
                    logger.info { "Initializing strategy: ${strategy.id} (${strategy.displayName})" }
                    strategy.initialize(workspaceRoot, config)
                }.onFailure { throwable ->
                    rethrowIfCancellationOrError(throwable)
                    logger.error { "Failed to initialize strategy '${strategy.id}': ${throwable.message}" }
                }.getOrNull()
            }
        }
    }

    private fun setupDependencyManager(config: ServerConfiguration): DependencyManager {
        logger.info { "Gradle build strategy: ${config.gradleBuildStrategy}" }
        if (config.javaHome != null) {
            logger.info { "Custom JAVA_HOME configured: ${config.javaHome}" }
        }

        val javaHomePath = config.javaHome?.let { Paths.get(it) }

        val gradleDaemonSettings = GradleDaemonSettings.withDaemonIdleMinutes(config.gradleDaemonIdleTimeoutMinutes)
        GradleConnectionPool.configure(gradleDaemonSettings)

        // Re-create build tools with configuration (specifically Gradle needs javaHome)
        val configuredBuildTools = availableBuildTools.map { tool ->
            if (tool is GradleBuildTool) {
                GradleBuildTool(javaHome = javaHomePath, daemonSettings = gradleDaemonSettings, authority = authority)
            } else {
                tool
            }
        }

        val newBuildToolManager = BuildToolManager(
            buildTools = configuredBuildTools,
            gradleBuildStrategy = config.gradleBuildStrategy,
        )
        buildToolManager = newBuildToolManager
        // Opt-in (#1235): one more Gradle operation per attempt, before the single model publication
        val targetObserver = if (config.gradleTargetClasspathsEnabled) {
            logger.info { "Gradle target classpaths enabled" }
            GradleTargetObserver(
                GradleScopedDependencyProducer(
                    javaHome = javaHomePath,
                    daemonSettings = gradleDaemonSettings,
                    authority = authority,
                ),
            )
        } else {
            null
        }
        val newDependencyManager = DependencyManager(newBuildToolManager, coroutineScope, authority, targetObserver)
        dependencyManager = newDependencyManager
        return newDependencyManager
    }

    private fun createProgressCallback(
        progressReporter: ProgressReporter,
        client: LanguageClient?,
        onStatusUpdate: StatusUpdateCallback,
    ): (Int, String) -> Unit = { percentage, message ->
        progressReporter.updateProgress(message, percentage)
        // Send status update for dependency resolution progress
        onStatusUpdate(Health.Ok, false, message, null, null, null, null)
        if (message.contains("Downloading Gradle distribution")) {
            client?.showMessage(
                MessageParams().apply {
                    type = MessageType.Info
                    this.message = message
                },
            )
        }
    }

    private data class CompletionCallbackContext(
        val workspaceRoot: Path,
        val config: ServerConfiguration,
        val textDocumentServiceRefresh: () -> Unit,
        val progressReporter: ProgressReporter,
        val client: LanguageClient?,
        val onStatusUpdate: StatusUpdateCallback,
        val dependencyPhase: PhaseRun?,
    )

    private fun createCompletionCallback(context: CompletionCallbackContext): (WorkspaceResolution) -> Unit =
        { resolution ->
            // Check if resolution failed
            when (resolution.status) {
                is ResolutionStatus.Failed -> {
                    handleFailedResolution(context, resolution.status as ResolutionStatus.Failed)
                }
                else -> {
                    // Success or Warning - proceed with normal flow
                    context.dependencyPhase?.complete()
                    logger.info {
                        "Dependencies resolved: ${resolution.dependencies.size} JARs, " +
                            "${resolution.sourceDirectories.size} source directories"
                    }

                    selectGroovyRuntime(context.config, resolution.dependencies)

                    publishAndIndex(context, resolution)
                }
            }
        }

    private fun publishAndIndex(context: CompletionCallbackContext, resolution: WorkspaceResolution) {
        val coldIndex = compilationService.armColdIndex()
        var handedOff = false
        try {
            startupPhases.measure(StartupPhase.WORKSPACE_MODEL_PUBLISH) {
                compilationService.updateWorkspaceModel(
                    workspaceRoot = context.workspaceRoot,
                    dependencies = resolution.dependencies,
                    sourceDirectories = resolution.sourceDirectories,
                    targets = resolution.targetDependencies,
                )
            }
            sourceRootWatchers.sync(
                compilationService.workspaceManager.getSourceRoots(),
                context.workspaceRoot,
            )
            classpathRestamper?.let { restamper ->
                classpathDirectoryWatchers.sync(restamper.watchedDirectories(context.workspaceRoot))
            }
            context.textDocumentServiceRefresh()

            context.progressReporter.complete(dependencyProgressText(resolution))

            val toolName = dependencyManager?.getCurrentBuildToolName() ?: "Build Tool"
            if (context.client != null) {
                val notice = dependencyLoadNotice(resolution, toolName)
                logger.info { "Sending completion notification to client: ${notice.message}" }
                context.client.showMessage(notice)
                val notices = shownNotices.firstShown(context.workspaceRoot, resolution.notices)
                buildToolNotices(notices).forEach { context.client.showMessage(it) }
            } else {
                logger.warn { "Cannot send completion showMessage - client is null" }
            }

            workspaceIndexer.startIndexing(
                context.client,
                if (resolution.isUntrusted) {
                    untrustedStatus(
                        context.onStatusUpdate,
                    )
                } else {
                    context.onStatusUpdate
                },
                strategyInitJobs,
                context.config,
                WorkspaceIndexer.IndexOptions(
                    context.progressReporter.supportsWorkDoneProgress,
                    coldIndex,
                    context.textDocumentServiceRefresh,
                ),
            )
            handedOff = true
        } finally {
            if (!handedOff) coldIndex.finish()
        }
    }

    private fun createErrorCallback(context: CompletionCallbackContext): (Exception) -> Unit = { error ->
        logger.error(error) { "Failed to resolve dependencies" }
        // FIXME(#2514): a watcher failure also reaches here while resolution goes on. The phase then ends as failed
        //   early, and the later phases record their real run once it happens.
        //   See: https://github.com/albertocavalcante/gvy/issues/2514
        context.dependencyPhase?.fail()
        skipPhasesFrom(StartupPhase.WORKSPACE_MODEL_PUBLISH)
        selectGroovyRuntime(context.config, emptyList())
        context.textDocumentServiceRefresh()
        context.progressReporter.completeWithError("Failed to load dependencies: ${error.message}")
        context.client?.showMessage(
            MessageParams().apply {
                type = MessageType.Warning
                message = "Could not load build dependencies - LSP will work with project files only"
            },
        )
        // Signal warning state but still quiescent (ready for requests, but degraded)
        coroutineScope.launch(indexingDispatcher) {
            strategyInitJobs.forEach { it.join() }
            val message = "Dependencies failed: ${error.message}"
            context.onStatusUpdate(Health.Warning, true, message, null, null, null, null)
        }
    }

    private fun handleFailedResolution(context: CompletionCallbackContext, status: ResolutionStatus.Failed) {
        logger.error { "Dependency resolution failed: ${status.code} - ${status.message}" }
        context.dependencyPhase?.fail()
        skipPhasesFrom(StartupPhase.WORKSPACE_MODEL_PUBLISH)

        // Select the Groovy version for no dependencies, together with its worker
        selectGroovyRuntime(context.config, emptyList())
        // Open documents were checked, if at all, before the version was known
        context.textDocumentServiceRefresh()

        // Complete progress with error
        context.progressReporter.completeWithError(status.message)

        // Convert to ErrorDetails
        val errorDetails = convertToErrorDetails(status)

        // Send status update with error code and details
        coroutineScope.launch(indexingDispatcher) {
            strategyInitJobs.forEach { it.join() }
            context.onStatusUpdate(
                Health.Warning,
                true,
                status.message,
                null,
                null,
                status.code,
                errorDetails,
            )
        }
    }

    /**
     * Converts a ResolutionStatus.Failed to structured ErrorDetails.
     */
    internal fun convertToErrorDetails(status: ResolutionStatus.Failed): ErrorDetails? = when (status.code) {
        ResolutionCodes.TOOLCHAIN_PROVISIONING_FAILED ->
            toolchainError(status.details as? ResolutionFailureDetail.ToolchainProvisioning)
        ResolutionCodes.GRADLE_JDK_INCOMPATIBLE ->
            gradleJdkError(status.details as? ResolutionFailureDetail.GradleJdkIncompatible)
        ResolutionCodes.GROOVY_JDK_INCOMPATIBLE ->
            groovyJdkError(status.details as? ResolutionFailureDetail.GroovyJdkIncompatible)
        else -> GenericError(
            errorCode = status.code,
            details = emptyMap(),
            suggestions = emptyList(),
        )
    }

    /** A detail of another kind, or none, renders the code's default payload. */
    private fun toolchainError(detail: ResolutionFailureDetail.ToolchainProvisioning?) = ToolchainProvisioningError(
        requiredVersion = detail?.requiredVersion,
        vendor = detail?.vendor,
        platform = detail?.platform,
    )

    private fun gradleJdkError(detail: ResolutionFailureDetail.GradleJdkIncompatible?) = GradleJdkIncompatibleError(
        gradleVersion = detail?.gradleVersion ?: "unknown",
        jdkVersion = detail?.jdkVersion ?: 0,
        minGradleVersion = detail?.minGradleVersion ?: "unknown",
        maxJdkVersion = detail?.maxJdkVersion,
        suggestions = detail?.suggestions ?: listOf(
            "Update Gradle wrapper to a newer version",
            "Or configure groovy.java.home to use a compatible JDK",
        ),
    )

    private fun groovyJdkError(detail: ResolutionFailureDetail.GroovyJdkIncompatible?) = GroovyJdkIncompatibleError(
        groovyVersion = null, // Could be extracted from project if available
        jdkVersion = detail?.jdkVersion ?: detail?.currentJdk ?: 0,
        classFileMajorVersion = detail?.majorVersion ?: 0,
        minGroovyVersion = null, // Could be computed from GroovyCompatibilityService
        maxJdkVersion = null, // Could be computed from GroovyCompatibilityService
        suggestions = detail?.suggestions ?: emptyList(),
    )

    private fun selectGroovyRuntime(config: ServerConfiguration, dependencies: List<Path>) {
        val info = groovyVersionResolver.resolve(dependencies, config.groovyLanguageVersion)
        selectWorker(info, config)
    }

    internal fun selectWorker(
        info: GroovyVersionInfo,
        config: ServerConfiguration,
        requiredFeatures: Set<WorkerFeature> = emptySet(),
    ) {
        val router = resolveWorkerRouter(config)
        val selected = router.select(info, requiredFeatures)
        // One call for the version and its worker, so a racing selection cannot pair them with another's
        compilationService.updateGroovySelection(info, selected)
    }

    private fun resolveWorkerRouter(config: ServerConfiguration): WorkerRouter {
        if (config.workerDescriptors.isEmpty()) {
            return workerRouter
        }
        return WorkerRouterFactory.fromConfig(config)
    }

    /**
     * Resolves the workspace root directory from the initialization parameters.
     *
     * It prioritizes the modern [InitializeParams.workspaceFolders] API, falling back
     * to the deprecated [InitializeParams.rootUri] and [InitializeParams.rootPath]
     * if no workspace folders are provided.
     *
     * @param params The initialization parameters from the client.
     * @return The resolved [Path] to the workspace root, or null if it cannot be determined.
     */
    fun getWorkspaceRoot(params: InitializeParams): Path? {
        val workspaceFolders = params.workspaceFolders
        if (!workspaceFolders.isNullOrEmpty()) {
            return parseUri(workspaceFolders.first().uri, "workspace folder URI")
        }

        @Suppress("DEPRECATION")
        val rootUri = params.rootUri

        @Suppress("DEPRECATION")
        val rootPath = params.rootPath

        return when {
            rootUri != null -> parseUri(rootUri, "root URI")
            rootPath != null -> parsePath(rootPath, "root path")
            else -> null
        }
    }

    private fun parseUri(uriString: String, description: String): Path? = try {
        Paths.get(URI.create(uriString))
    } catch (e: IllegalArgumentException) {
        logger.error(e) { "Invalid $description format: $uriString" }
        null
    } catch (e: FileSystemNotFoundException) {
        logger.error(e) { "File system not found for $description: $uriString" }
        null
    }

    private fun parsePath(pathString: String, description: String): Path? = try {
        Paths.get(pathString)
    } catch (e: InvalidPathException) {
        logger.error(e) { "Invalid $description: $pathString" }
        null
    }

    fun waitForDependencies(timeoutSeconds: Long = 60): Boolean = when (waitForDependencyStatus(timeoutSeconds)) {
        ResolutionStatus.Success, is ResolutionStatus.Warning -> true
        else -> false
    }

    /**
     * Waits up to [timeoutSeconds] for the dependency attempt to reach a terminal state and returns its status. Returns
     * null when there is no dependency manager, when the attempt ended without a status (cancelled or abandoned, back
     * to NOT_STARTED on two polls in a row), or when the wait timed out. Call it after `initialized` returns: that call
     * starts the attempt synchronously, so a lasting NOT_STARTED means the attempt ended rather than not yet begun. The
     * state and status come from one publication, so they always belong to the same attempt. An interrupt ends the wait
     * with [InterruptedException] and leaves the interrupt flag cleared, as [Thread.sleep] does.
     */
    fun waitForDependencyStatus(timeoutSeconds: Long = 60): ResolutionStatus? =
        awaitTerminalStatus(timeoutSeconds * MILLIS_PER_SECOND, { dependencyManager?.publication })

    fun shutdown() {
        dependencyManager?.cancel()
        strategyRegistry.shutdown()
    }
}

/** Whether nothing was imported because the session does not trust the workspace; not a failed or partial import. */
private val WorkspaceResolution.isUntrusted: Boolean
    get() = (status as? ResolutionStatus.Warning)?.code == WORKSPACE_NOT_TRUSTED

/**
 * Wraps [onStatusUpdate] for a session that does not trust the workspace: the final healthy, error-free quiescent
 * update keeps its counts but says why the build was not imported. Progress, warnings (such as a failed indexing run)
 * and real errors pass through unchanged. There are no error details, so a client shows no error popup for this
 * deliberate state.
 */
internal fun untrustedStatus(onStatusUpdate: StatusUpdateCallback): StatusUpdateCallback =
    { health, quiescent, message, indexed, total, errorCode, errorDetails ->
        if (health == Health.Ok && quiescent && errorCode == null) {
            onStatusUpdate(health, true, ExecutionGate.DENIED_MESSAGE, indexed, total, WORKSPACE_NOT_TRUSTED, null)
        } else {
            onStatusUpdate(health, quiescent, message, indexed, total, errorCode, errorDetails)
        }
    }

/** The final progress text: a partial resolution never claims a clean load. */
internal fun dependencyProgressText(resolution: WorkspaceResolution): String {
    val count = resolution.dependencies.size
    return if (resolution.isUntrusted) {
        ExecutionGate.DENIED_MESSAGE
    } else if (resolution.status is ResolutionStatus.Warning) {
        "⚠️ Ready with partial dependencies: $count loaded"
    } else {
        "✅ Ready: $count dependencies loaded"
    }
}

/**
 * The completion message for a usable resolution. A partial resolution ([ResolutionStatus.Warning]) is a
 * warning that carries the build tool's detail about what is missing, never the plain "loaded" notice.
 */
internal fun dependencyLoadNotice(resolution: WorkspaceResolution, toolName: String): MessageParams {
    val count = resolution.dependencies.size
    val status = resolution.status
    return MessageParams().apply {
        if (resolution.isUntrusted) {
            type = MessageType.Info
            message = ExecutionGate.DENIED_MESSAGE
        } else if (status is ResolutionStatus.Warning) {
            type = MessageType.Warning
            message = "Dependencies partially loaded: $count JARs from $toolName. ${status.message}"
        } else {
            type = MessageType.Info
            message = "Dependencies loaded: $count JARs from $toolName"
        }
    }
}
