// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import com.github.albertocavalcante.groovyparser.ast.NativeAstTreeConverter
import com.github.albertocavalcante.gvy.build.BuildTool
import com.github.albertocavalcante.gvy.build.ExecutionDeniedException
import com.github.albertocavalcante.gvy.build.TestCommand
import com.github.albertocavalcante.gvy.build.gradle.GradleConnectionPool
import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.compilation.ClasspathRestamper
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerCapabilitiesFactory
import com.github.albertocavalcante.gvy.gls.diagnostics.DiagnosticsRequestHandler
import com.github.albertocavalcante.gvy.gls.diagnostics.DiagnosticsRunResult
import com.github.albertocavalcante.gvy.gls.execution.FileExecutionRequestHandler
import com.github.albertocavalcante.gvy.gls.execution.FileExecutionResponse
import com.github.albertocavalcante.gvy.gls.execution.PrepareFileExecutionParams
import com.github.albertocavalcante.gvy.gls.project.DefaultProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.JenkinsProjectStrategy
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import com.github.albertocavalcante.gvy.gls.providers.ast.AstParams
import com.github.albertocavalcante.gvy.gls.providers.ast.AstRequestHandler
import com.github.albertocavalcante.gvy.gls.providers.ast.AstResult
import com.github.albertocavalcante.gvy.gls.providers.coverage.GetCoverageParams
import com.github.albertocavalcante.gvy.gls.providers.dependencies.DependenciesResult
import com.github.albertocavalcante.gvy.gls.providers.dependencies.DependencyRequestHandler
import com.github.albertocavalcante.gvy.gls.providers.dependencies.GetDependenciesParams
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderProfile
import com.github.albertocavalcante.gvy.gls.providers.indexing.ExportIndexParams
import com.github.albertocavalcante.gvy.gls.providers.testing.BuildToolInfo
import com.github.albertocavalcante.gvy.gls.providers.testing.DiscoverTestsParams
import com.github.albertocavalcante.gvy.gls.providers.testing.GetBuildToolInfoParams
import com.github.albertocavalcante.gvy.gls.providers.testing.GetTestResultsParams
import com.github.albertocavalcante.gvy.gls.providers.testing.RunTestParams
import com.github.albertocavalcante.gvy.gls.providers.testing.TestRequestDelegate
import com.github.albertocavalcante.gvy.gls.providers.testing.TestSuite
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.GroovyLanguageClient
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentService
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentServiceOptions
import com.github.albertocavalcante.gvy.gls.services.GroovyWorkspaceService
import com.github.albertocavalcante.gvy.gls.services.Health
import com.github.albertocavalcante.gvy.gls.services.IndexExportService
import com.github.albertocavalcante.gvy.gls.services.ProjectStartupManager
import com.github.albertocavalcante.gvy.gls.services.StatusNotification
import com.github.albertocavalcante.gvy.gls.services.TargetVersionNotices
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigationService
import com.github.albertocavalcante.gvy.gls.telemetry.LspRequestMetrics
import com.github.albertocavalcante.gvy.gls.telemetry.RuntimeTelemetrySnapshot
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhase
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhaseRecorder
import com.github.albertocavalcante.gvy.gls.telemetry.WorkspaceHealthStats
import com.github.albertocavalcante.gvy.gls.telemetry.cacheTelemetryStats
import com.github.albertocavalcante.gvy.gls.telemetry.dependencyResolutionCategory
import com.github.albertocavalcante.gvy.gls.telemetry.measure
import com.github.albertocavalcante.gvy.gls.telemetry.semanticDbStats
import com.github.albertocavalcante.gvy.gls.telemetry.serverStats
import com.github.albertocavalcante.gvy.gls.transport.lsp4j.configurationPayload
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.verification.HoverEngineObservation
import com.github.albertocavalcante.gvy.gls.verification.observeRuntime
import com.github.albertocavalcante.gvy.gls.verification.runtimeFacts
import com.github.albertocavalcante.gvy.junit.JUnit5TestDetector
import com.github.albertocavalcante.gvy.junit4.JUnit4TestDetector
import com.github.albertocavalcante.gvy.testing.registry.TestFrameworkRegistry
import com.github.albertocavalcante.gvy.testing.spock.SpockTestDetector
import com.github.albertocavalcante.reports.coverage.model.CoverageResponse
import com.github.albertocavalcante.reports.results.model.TestResultsResponse
import com.google.gson.Gson
import com.google.gson.JsonElement
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import kotlinx.coroutines.isActive
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.services.JsonNotification
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageClientAware
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val GRADLE_POOL_SHUTDOWN_TIMEOUT_SECONDS = 15L
private const val PARENT_EXIT_SHUTDOWN_TIMEOUT_SECONDS = 20L
private const val MAX_PENDING_ANALYSIS_SESSIONS = 1024
private const val MAX_ANALYSIS_SESSION_LENGTH = 128

@Suppress(
    "LongParameterList", // all defaulted: test seams, plus the launcher's BSP switch
    "TooManyFunctions", // LSP4J LanguageServer overrides plus 14 @JsonRequest/@JsonNotification endpoints
)
class GroovyLanguageServer(
    private val parentClassLoader: ClassLoader = ClassLoader.getPlatformClassLoader(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val processLiveness: ProcessLiveness = SystemProcessLiveness,
    private val exitProcess: (Int) -> Unit = { kotlin.system.exitProcess(it) },
    private val shutdownExecutor: Executor = ForkJoinPool.commonPool(),
    private val startupPhases: StartupPhaseRecorder = StartupPhaseRecorder(),
    /** Whether `.bsp` connection files may be used; see [analysisBuildTools]. Off unless the launcher asked. */
    bspEnabled: Boolean = false,
    /** Whether the launching client speaks the trust protocol (`--trust-from-client`). */
    trustFromClient: Boolean = false,
    /**
     * Whether [shutdown] tears down JVM-global pools such as [GradleConnectionPool]
     * (false in multi-client socket mode).
     */
    private val shutdownSharedPools: Boolean = true,
) : LanguageServer,
    LanguageClientAware {

    private val logger = KotlinLogging.logger {}
    private val gson = Gson()

    // Base client for standard LSP notifications (showMessage, publishDiagnostics, etc.)
    private val baseClientRef = SharedValue<LanguageClient?>(null)
    private var baseClient: LanguageClient?
        get() = baseClientRef.value
        set(value) {
            baseClientRef.set(value)
        }

    // Extended client for Groovy-specific notifications (groovy/status). May be null if
    // the client doesn't support the GroovyLanguageClient interface.
    private val groovyClientRef = SharedValue<GroovyLanguageClient?>(null)
    private var groovyClient: GroovyLanguageClient?
        get() = groovyClientRef.value
        set(value) {
            groovyClientRef.set(value)
        }

    private val coroutineScope = CoroutineScope(dispatcher + SupervisorJob())

    // Exits the server when the editor process dies, so the JVM is not orphaned.
    // The callback runs on its own daemon thread: a parent that is already dead completes the
    // watch immediately, and that must not block `initialize` while shutdown runs.
    private val parentWatchdog = ParentProcessWatchdog(processLiveness) {
        Thread({ handleParentExit() }, "gls-parent-exit").apply { isDaemon = true }.start()
    }

    private val shutdownStarted = OnceFlag()

    /** Claimed by the first of the parent watchdog and the closed-input path to shut down and exit. */
    private val exitingAfterInputLoss = OnceFlag()

    /** True once the client has requested `shutdown` (or the parent died and we shut down). */
    internal val shutdownRequested: Boolean
        get() = shutdownStarted.isSet

    internal val isCoroutineScopeActive: Boolean
        get() = coroutineScope.isActive

    private fun handleParentExit() {
        shutdownThenExit(reason = "parent exit")
    }

    /**
     * The client's input ended without `exit`: the client crashed, was killed or closed its pipe, so nobody is left
     * to send `exit`. Shut down as for a dead parent and leave. Blocks until shutdown finishes or times out, then
     * calls [exitProcess].
     */
    fun onClientInputClosed() {
        logger.info { "Client input closed without exit" }
        shutdownThenExit(reason = "client input closed")
    }

    private fun shutdownThenExit(reason: String) {
        // Only the first caller (parent watchdog or closed input) shuts down and exits. A concurrent second caller
        // would see the flag the first one sets and misreport an unclean exit as clean (0), or exit twice.
        if (!exitingAfterInputLoss.trySet()) {
            logger.debug { "Already exiting; ignoring $reason" }
            return
        }
        // shutdown() is idempotent, so a prior client-requested shutdown is not repeated.
        // LSP convention: exit code 0 only if shutdown was requested before exit.
        val clean = shutdownRequested
        runCatching { shutdown().get(PARENT_EXIT_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            .onFailure { logger.warn(it) { "Shutdown after $reason did not complete cleanly" } }
        exitProcess(if (clean) 0 else 1)
    }

    // Shared Services
    private val documentProvider = DocumentProvider()
    private val sourceNavigator = SourceNavigationService()
    private val requestMetrics = LspRequestMetrics()

    private val compilationService = GroovyCompilationService(
        parentClassLoader = parentClassLoader,
        documentProvider = documentProvider,
        sourceNavigator = sourceNavigator,
    )

    private val documentAnalysisSessions = java.util.concurrent.ConcurrentHashMap<URI, String>()

    // A file whose target Groovy line differs from the loaded compiler's: one notice per context, and the state of
    // each context in groovy/runtimeFacts.
    private val targetVersionNotices = TargetVersionNotices(
        client = { baseClient },
        workspaceRoot = { compilationService.workspaceManager.current().root },
        overrideSetting = { compilationService.serverConfiguration.groovyLanguageVersion },
    )

    init {
        compilationService.targetObserver = targetVersionNotices::observe
    }

    // Services
    private val textDocumentService = GroovyTextDocumentService(
        coroutineScope = coroutineScope,
        compilationService = compilationService,
        options = GroovyTextDocumentServiceOptions(
            client = { baseClient },
            documentAnalysisSupported = {
                val experimental = gson.toJsonTree(clientCapabilities?.experimental)
                experimental?.isJsonObject == true &&
                    experimental.asJsonObject.get("groovyDocumentAnalysis")?.let {
                        it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean
                    } == true
            },
            documentAnalysisSession = { documentAnalysisSessions.remove(it) },
            documentProvider = documentProvider,
            sourceNavigator = sourceNavigator,
            requestMetrics = requestMetrics,
        ),
    )

    private val diagnosticsRequestHandler = DiagnosticsRequestHandler(
        coroutineScope,
        textDocumentService::awaitCurrentDiagnostics,
    )

    /** Notices classpath entries replaced between dependency observations (#1364). */
    private val classpathRestamper = ClasspathRestamper(compilationService, coroutineScope)
    private val workspaceService = GroovyWorkspaceService(
        compilationService,
        compilationService.symbolIndexingService,
        coroutineScope,
        textDocumentService,
        classpathRestamper = classpathRestamper,
        onBuildFilesChanged = { paths -> startupManager.dependencyManager?.onWatchedFilesChanged(paths) },
    )

    // Helpers
    private val sessionAuthority = SessionAuthority(trustFromClient)
    private val availableBuildTools: List<BuildTool> = analysisBuildTools(bspEnabled, sessionAuthority)
    private val strategyRegistry = ProjectStrategyRegistry(
        listOf(
            JenkinsProjectStrategy(coroutineScope, workspaceFolders = { textDocumentService.workspaceFolders }),
            DefaultProjectStrategy(),
        ),
    )
    private val startupManager = ProjectStartupManager(
        compilationService,
        availableBuildTools,
        coroutineScope,
        strategyRegistry,
        classpathRestamper = classpathRestamper,
        startupPhases = startupPhases,
        authority = sessionAuthority,
    )
    private val fileExecutionRequestHandler = FileExecutionRequestHandler(
        documents = documentProvider,
        workspaceFolders = { executionWorkspaceFolders() },
        sourceRoots = { compilationService.workspaceManager.getSourceRoots() },
        model = { root, javaHome ->
            try {
                startupManager.buildToolManager?.executionContexts(root, javaHome)
            } catch (_: ExecutionDeniedException) {
                // An untrusted workspace has no execution model; the handler answers that it is unavailable.
                null
            }
        },
        authority = sessionAuthority,
    )
    private val testRequestDelegate =
        TestRequestDelegate(
            coroutineScope,
            compilationService,
            buildToolManagerProvider = { startupManager.buildToolManager },
        )
    private val dependencyRequestHandler =
        DependencyRequestHandler(
            coroutineScope,
            buildToolManagerProvider = { startupManager.buildToolManager },
            workspaceRootProvider = { savedInitParams?.let { startupManager.getWorkspaceRoot(it) } },
        )
    private val indexExportService = IndexExportService { startupManager.buildToolManager }
    private val astRequestHandler = AstRequestHandler(
        compilationService,
        NativeAstTreeConverter(),
        documentProvider,
        coroutineScope,
    )

    // State

    // A plain field: initialize writes it and the custom requests read it, all on the LSP4J listener thread, which
    // delivers one message at a time.
    private var implementationRequestsReady = false

    private val savedInitParamsRef = SharedValue<InitializeParams?>(null)
    private var savedInitParams: InitializeParams?
        get() = savedInitParamsRef.value
        set(value) {
            savedInitParamsRef.set(value)
        }

    private val clientCapabilitiesRef = SharedValue<ClientCapabilities?>(null)
    private var clientCapabilities: ClientCapabilities?
        get() = clientCapabilitiesRef.value
        set(value) {
            clientCapabilitiesRef.set(value)
        }

    private val savedInitOptionsMapRef = SharedValue<Map<String, Any>?>(null)
    private var savedInitOptionsMap: Map<String, Any>?
        get() = savedInitOptionsMapRef.value
        set(value) {
            savedInitOptionsMapRef.set(value)
        }

    init {
        // Register test framework detectors
        TestFrameworkRegistry.default.registerIfAbsent(SpockTestDetector())
        TestFrameworkRegistry.default.registerIfAbsent(JUnit5TestDetector())
        TestFrameworkRegistry.default.registerIfAbsent(JUnit4TestDetector())
    }

    override fun connect(client: LanguageClient) {
        logger.info { "Connected to language client" }
        // Always store base client for standard LSP operations
        this.baseClient = client

        // Try to cast to GroovyLanguageClient for extended notifications.
        // LSP4J creates a proxy that implements all interfaces registered on the Launcher.
        this.groovyClient = client as? GroovyLanguageClient
        if (this.groovyClient == null) {
            logger.info { "Client does not support GroovyLanguageClient interface - status notifications disabled" }
        }
    }

    /**
     * Sends a status notification to the client.
     *
     * Provides explicit server status updates for clients to track server state.
     * Based on rust-analyzer's `experimental/serverStatus` notification pattern.
     *
     * @param notification The status notification to send to the client.
     */
    internal fun sendStatus(notification: StatusNotification = StatusNotification()) {
        try {
            groovyClient?.groovyStatus(notification)
            logger.debug {
                "Sent status notification: health=${notification.health}, " +
                    "quiescent=${notification.quiescent}, message=${notification.message}"
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Best-effort LSP notification boundary: client proxy failures must not abort server lifecycle.
            rethrowIfCancellationOrError(e)
            logger.debug(e) { "Could not send status notification: ${e.message}" }
        }
    }

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> =
        startupPhases.measure(StartupPhase.LSP_INITIALIZE) { initializeServer(params) }

    private fun initializeServer(params: InitializeParams): CompletableFuture<InitializeResult> {
        logger.info { "Initializing Groovy Language Server..." }
        logger.info { Version.info.startupLine() }
        logger.info { "Client: ${params.clientInfo?.name ?: "Unknown"}" }
        logger.info { "Root URI: ${params.workspaceFolders?.firstOrNull()?.uri ?: "None"}" }

        savedInitParams = params
        textDocumentService.updateWorkspaceFolders(workspaceFolderPaths(params))
        parentWatchdog.watch(params.processId)
        clientCapabilities = params.capabilities

        val linkSupport = params.capabilities?.textDocument?.definition?.linkSupport == true
        textDocumentService.updateDefinitionLinkSupport(linkSupport)
        textDocumentService.updateHierarchicalDocumentSymbolSupport(
            params.capabilities?.textDocument?.documentSymbol?.hierarchicalDocumentSymbolSupport == true,
        )
        textDocumentService.updateSnippetSupport(
            params.capabilities?.textDocument?.completion?.completionItem?.snippetSupport == true,
        )
        textDocumentService.updateLabelDetailsSupport(
            params.capabilities?.textDocument?.completion?.completionItem?.labelDetailsSupport == true,
        )
        textDocumentService.updateHoverRenderProfile(
            negotiateHoverRenderProfile(params.capabilities?.textDocument?.hover?.contentFormat),
        )

        sessionAuthority.readInitializationOptions(params.initializationOptions)
        val initOptionsMap = parseInitOptions(params.initializationOptions, logger)
        savedInitOptionsMap = initOptionsMap
        workspaceService.initializeConfiguration(initOptionsMap)

        val initializeResult = ServerCapabilitiesFactory.createInitializeResult(
            prepareRenameSupport = params.capabilities?.textDocument?.rename?.prepareSupport == true,
        )

        initializeResult.capabilities.experimental = mapOf("groovyDocumentAnalysis" to true)

        implementationRequestsReady = true
        logger.info { "LSP initialized - ready for requests" }
        return CompletableFuture.completedFuture(initializeResult)
    }

    override fun initialized(params: InitializedParams) {
        logger.info { "Server initialized - starting async dependency resolution" }

        // Send starting status before async work begins
        sendStatus(StatusNotification(health = Health.Ok, quiescent = false, message = "Initializing workspace..."))

        startupManager.registerFileWatchers(baseClient, clientCapabilities)
        // A tick does nothing until target evidence is published, and ends with the server's scope.
        classpathRestamper.start()

        startupManager.startAsyncDependencyResolution(
            client = baseClient,
            initParams = savedInitParams,
            initOptionsMap = savedInitOptionsMap,
            textDocumentServiceRefresh = { textDocumentService.refreshOpenDocuments() },
            onStatusUpdate = { health, quiescent, message, filesIndexed, filesTotal, errorCode, errorDetails ->
                sendStatus(
                    StatusNotification(health, quiescent, message, filesIndexed, filesTotal, errorCode, errorDetails),
                )
            },
        )
    }

    /**
     * Every caller gets its own dependent view of the one shutdown run, so a caller that cancels or fails
     * its future cannot cancel the run or disturb another caller (including the parent watchdog).
     */
    override fun shutdown(): CompletableFuture<Any?> {
        shutdownStarted.set()
        return shutdownRun.copy()
    }

    // Created at most once, so repeated shutdown requests (client plus watchdog) share one run. It is never
    // handed out, so no caller can cancel it, and it completes (normally or not) even if the executor refuses
    // the task.
    private val shutdownRun: CompletableFuture<Any?> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val run = CompletableFuture<Any?>()
        runCatching {
            shutdownExecutor.execute {
                runCatching { doShutdown() }.fold(run::complete, run::completeExceptionally).let {}
            }
        }.onFailure(run::completeExceptionally)
        run
    }

    internal fun doShutdown(
        shutdownStartup: () -> Unit = startupManager::shutdown,
        shutdownSharedPool: () -> Unit = { shutdownGradleConnectionPool(logger) },
        cancelRequests: () -> Unit = { coroutineScope.cancel() },
        shutdownCompilation: () -> Unit = compilationService::shutdown,
    ): Any? {
        logger.info { "Shutting down Groovy Language Server..." }
        runShutdownStep("startup manager", logger, shutdownStartup)
        if (shutdownSharedPools) {
            runShutdownStep("Gradle connection pool", logger, shutdownSharedPool)
        }
        // Requests first, so none sees the compilation shutdown as a retirement to report.
        runShutdownStep("coroutine scope", logger, cancelRequests)
        runShutdownStep("compilation service", logger, shutdownCompilation)
        return null
    }

    /** LSP: the server process exits with 0 if `shutdown` was requested first, otherwise 1. */
    override fun exit() {
        logger.info { "Exiting Groovy Language Server" }
        exitProcess(if (shutdownRequested) 0 else 1)
    }

    override fun getTextDocumentService(): TextDocumentService = textDocumentService
    override fun getWorkspaceService(): WorkspaceService = workspaceService

    // ============================================================================
    // CUSTOM LSP METHODS
    // ============================================================================

    /**
     * Versioned server runtime and current hover-engine facts. The engine is observed at request time and is not
     * an attribution to any earlier hover. Optional values are omitted unless their state is known.
     */
    @JsonNotification("groovy/documentAnalysisSession")
    fun documentAnalysisSession(params: JsonElement?) {
        val obj = params?.takeIf { it.isJsonObject }?.asJsonObject ?: return
        val uri = obj.get("uri")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return
        val session = obj.get("sessionId")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?: return
        if (session.length > MAX_ANALYSIS_SESSION_LENGTH || session.isEmpty()) return
        val parsed = try {
            URI.create(uri)
        } catch (_: IllegalArgumentException) {
            return
        }
        synchronized(documentAnalysisSessions) {
            if (documentAnalysisSessions.size < MAX_PENDING_ANALYSIS_SESSIONS ||
                documentAnalysisSessions.containsKey(parsed)
            ) {
                documentAnalysisSessions[parsed] = session
            }
        }
    }

    /** The client's change of the workspace's trust, honoured only with `--trust-from-client`; see SessionAuthority. */
    @JsonNotification("gvy/authorityChanged")
    fun authorityChanged(params: JsonElement?) {
        if (shutdownRequested) return
        if (sessionAuthority.readChange(params)) startupManager.reimport()
    }

    @JsonRequest("groovy/runtimeFacts")
    fun runtimeFacts(): CompletableFuture<JsonElement> {
        val error = customRequestLifecycleError()
        if (error != null) {
            return CompletableFuture.failedFuture(ResponseErrorException(error))
        }
        val facts = runtimeFacts(
            Version.info,
            observeRuntime(),
            HoverEngineObservation.NATIVE,
            targetVersionNotices.snapshot(),
        )
        return CompletableFuture.completedFuture(gson.toJsonTree(facts))
    }

    /**
     * Versioned startup timings: numbers, booleans, fixed phase and status words, and the pattern-checked build
     * version and commit that `groovy/runtimeFacts` also reports. No paths, URIs, project names or exception text.
     */
    @JsonRequest("groovy/serverStats")
    fun serverStats(): CompletableFuture<JsonElement> {
        val error = customRequestLifecycleError()
        if (error != null) {
            return CompletableFuture.failedFuture(ResponseErrorException(error))
        }
        val dependencyStatus = dependencyResolutionCategory(startupManager.dependencyManager?.publication).wireName
        val stats = serverStats(
            Version.info,
            startupPhases.snapshot(),
            compilationService.compilationStats(),
            RuntimeTelemetrySnapshot(
                cache = cacheTelemetryStats(compilationService.getCacheStatistics()),
                semanticDb = semanticDbStats(compilationService.semanticDbTotals()),
                workspace = WorkspaceHealthStats(
                    openDocumentCount = documentProvider.getAllUris().size,
                    classpathEntryCount = compilationService.workspaceManager.current().classpath.size,
                    dependencyResolutionStatus = dependencyStatus,
                ),
                requests = requestMetrics.snapshot(),
            ),
        )
        return CompletableFuture.completedFuture(gson.toJsonTree(stats))
    }

    @JsonRequest("groovy/awaitDiagnostics")
    fun awaitDiagnostics(params: JsonElement?): CompletableFuture<DiagnosticsRunResult> {
        val error = customRequestLifecycleError()
        if (error != null) {
            return CompletableFuture.failedFuture(ResponseErrorException(error))
        }
        return diagnosticsRequestHandler.awaitDiagnostics(params)
    }

    private fun customRequestLifecycleError(): ResponseError? = when {
        shutdownRequested -> ResponseError(ResponseErrorCode.InvalidRequest, "Server is shutting down", null)
        !implementationRequestsReady ->
            ResponseError(ResponseErrorCode.ServerNotInitialized, "Server is not initialized", null)
        else -> null
    }

    @JsonRequest("groovy/prepareFileExecution")
    fun prepareFileExecution(params: PrepareFileExecutionParams): CompletableFuture<FileExecutionResponse> {
        val error = customRequestLifecycleError()
        if (error != null) return CompletableFuture.failedFuture(ResponseErrorException(error))
        return coroutineScope.future { fileExecutionRequestHandler.prepare(params) }
    }

    private fun executionWorkspaceFolders(): List<Path> {
        val params = savedInitParams ?: return emptyList()
        val folders = params.workspaceFolders
        if (folders.isNullOrEmpty()) return listOfNotNull(startupManager.getWorkspaceRoot(params))
        return folders.mapNotNull { folder ->
            try {
                val uri = URI.create(folder.uri)
                if (uri.scheme == "file") Path.of(uri) else null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    @JsonRequest("groovy/discoverTests")
    fun discoverTests(params: DiscoverTestsParams): CompletableFuture<List<TestSuite>> =
        testRequestDelegate.discoverTests(params)

    @JsonRequest("groovy/runTest")
    fun runTest(params: RunTestParams): CompletableFuture<TestCommand> = testRequestDelegate.runTest(params)

    @JsonRequest("groovy/getBuildToolInfo")
    fun getBuildToolInfo(params: GetBuildToolInfoParams): CompletableFuture<BuildToolInfo> =
        testRequestDelegate.getBuildToolInfo(params)

    @JsonRequest("groovy/exportIndex")
    fun exportIndex(params: ExportIndexParams): CompletableFuture<String> {
        val error = customRequestLifecycleError()
        if (error != null) return CompletableFuture.failedFuture(ResponseErrorException(error))
        return coroutineScope.future(Dispatchers.IO) {
            val rootPath = savedInitParams?.let { startupManager.getWorkspaceRoot(it) }
                ?: error("No workspace root found")
            indexExportService.exportIndex(params, rootPath, confineOutputToWorkspace = true)
        }
    }

    @JsonRequest("groovy/ast")
    fun getAst(params: AstParams?): CompletableFuture<AstResult> = astRequestHandler.getAst(params)

    @JsonRequest("groovy/getTestResults")
    fun getTestResults(params: GetTestResultsParams): CompletableFuture<TestResultsResponse> =
        testRequestDelegate.getTestResults(params)

    @JsonRequest("groovy/getCoverage")
    fun getCoverage(params: GetCoverageParams): CompletableFuture<CoverageResponse> =
        testRequestDelegate.getCoverage(params)

    @JsonRequest("groovy/workspace/dependencies")
    fun getDependencies(params: GetDependenciesParams): CompletableFuture<DependenciesResult> =
        dependencyRequestHandler.getDependencies(params)

    // Exposed for testing/CLI
    fun waitForDependencies(timeoutSeconds: Long = 60): Boolean = startupManager.waitForDependencies(timeoutSeconds)

    fun waitForDependencyStatus(timeoutSeconds: Long = 60) = startupManager.waitForDependencyStatus(timeoutSeconds)
}

private fun negotiateHoverRenderProfile(contentFormats: List<String>?): HoverRenderProfile {
    val preferred = contentFormats.orEmpty().firstOrNull {
        it == MarkupKind.MARKDOWN || it == MarkupKind.PLAINTEXT
    }
    return if (preferred == MarkupKind.PLAINTEXT) {
        HoverRenderProfile.PLAIN_TEXT
    } else {
        HoverRenderProfile.STANDARD_MARKDOWN
    }
}

private fun workspaceFolderPaths(params: InitializeParams): List<Path> =
    params.workspaceFolders.orEmpty().mapNotNull { folder ->
        runCatching { java.nio.file.Paths.get(URI.create(folder.uri)) }.getOrNull()
    }

private fun parseInitOptions(options: Any?, logger: io.github.oshai.kotlinlogging.KLogger): Map<String, Any> {
    if (options == null) return emptyMap()
    return configurationPayload(options) ?: run {
        logger.warn { "Invalid initialization options type or content: ${options.javaClass.name}" }
        emptyMap()
    }
}

private fun shutdownGradleConnectionPool(logger: io.github.oshai.kotlinlogging.KLogger) {
    val poolShutdown = CompletableFuture.runAsync { GradleConnectionPool.shutdown() }
    try {
        poolShutdown.get(GRADLE_POOL_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        logger.warn(e) {
            "Gradle connection pool shutdown exceeded $GRADLE_POOL_SHUTDOWN_TIMEOUT_SECONDS seconds; " +
                "continuing shutdown"
        }
        poolShutdown.cancel(true)
    } catch (e: InterruptedException) {
        poolShutdown.cancel(true)
        Thread.currentThread().interrupt()
        throw e
    }
}

@Suppress("TooGenericExceptionCaught")
private fun runShutdownStep(stepName: String, logger: io.github.oshai.kotlinlogging.KLogger, action: () -> Unit) {
    try {
        action()
    } catch (e: CancellationException) {
        logger.debug(e) { "Shutdown step '$stepName' cancelled" }
    } catch (e: Exception) {
        logger.error(e) { "Shutdown step '$stepName' failed; continuing shutdown" }
    }
}
