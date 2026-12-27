// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.groovyparser.ast.symbols.SymbolIndex
import com.github.albertocavalcante.groovyparser.ast.symbols.buildFromVisitor
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.diagnostics.codenarc.AnalysisCompileProfile
import com.github.albertocavalcante.gvy.diagnostics.codenarc.CodeNarcDiagnosticProvider
import com.github.albertocavalcante.gvy.diagnostics.codenarc.HierarchicalRulesetResolver
import com.github.albertocavalcante.gvy.gls.codenarc.WorkspaceConfiguration
import com.github.albertocavalcante.gvy.gls.compilation.CompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.SnapshotQuery
import com.github.albertocavalcante.gvy.gls.compilation.SnapshotSource
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.diagnostics.DiagnosticsOrchestrator
import com.github.albertocavalcante.gvy.gls.diagnostics.DiagnosticsRunResult
import com.github.albertocavalcante.gvy.gls.execution.discoverEntryPoints
import com.github.albertocavalcante.gvy.gls.providers.SignatureHelpProvider
import com.github.albertocavalcante.gvy.gls.providers.callhierarchy.CallHierarchyProvider
import com.github.albertocavalcante.gvy.gls.providers.codeaction.CodeActionProvider
import com.github.albertocavalcante.gvy.gls.providers.codelens.TestCodeLensProvider
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider
import com.github.albertocavalcante.gvy.gls.providers.completion.forClient
import com.github.albertocavalcante.gvy.gls.providers.crossfile.CrossFileOperationsHandler
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.DiagnosticProviderAdapter
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.UnusedImportDiagnosticProvider
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.CustomRulesProvider
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.builtin.BuiltinRules
import com.github.albertocavalcante.gvy.gls.providers.folding.FoldingRangeRequestHandler
import com.github.albertocavalcante.gvy.gls.providers.highlight.DocumentHighlightProvider
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverRequestHandler
import com.github.albertocavalcante.gvy.gls.providers.inlayhints.InlayHintsProvider
import com.github.albertocavalcante.gvy.gls.providers.rename.RenameProvider
import com.github.albertocavalcante.gvy.gls.providers.rename.RenameRefusedException
import com.github.albertocavalcante.gvy.gls.providers.rename.WorkspaceTextCache
import com.github.albertocavalcante.gvy.gls.providers.rename.WorkspaceWalkCache
import com.github.albertocavalcante.gvy.gls.providers.selection.SelectionRangeProvider
import com.github.albertocavalcante.gvy.gls.providers.semantictokens.SemanticTokensHandler
import com.github.albertocavalcante.gvy.gls.providers.symbols.buildDocumentOutline
import com.github.albertocavalcante.gvy.gls.providers.symbols.flattenOutline
import com.github.albertocavalcante.gvy.gls.providers.typedefinition.TypeDefinitionProvider
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigationService
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigator
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.gvy.jenkins.JenkinsFileDetector
import com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.nativeapi.ParseMode
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.future
import kotlinx.coroutines.launch
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.CallHierarchyIncomingCall
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyItem
import org.eclipse.lsp4j.CallHierarchyOutgoingCall
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CodeLens
import org.eclipse.lsp4j.CodeLensParams
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentHighlight
import org.eclipse.lsp4j.DocumentHighlightParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.FoldingRange
import org.eclipse.lsp4j.FoldingRangeRequestParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PrepareRenameDefaultBehavior
import org.eclipse.lsp4j.PrepareRenameParams
import org.eclipse.lsp4j.PrepareRenameResult
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.SelectionRange
import org.eclipse.lsp4j.SelectionRangeParams
import org.eclipse.lsp4j.SemanticTokens
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.TypeDefinitionParams
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.Either3
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.TextDocumentService
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

data class GroovyTextDocumentServiceOptions(
    val serverConfiguration: ServerConfiguration = ServerConfiguration(),
    val client: () -> LanguageClient? = { null },
    val documentAnalysisSupported: () -> Boolean = { false },
    val documentAnalysisSession: (URI) -> String? = { null },
    val documentProvider: DocumentProvider? = null,
    val formatter: Formatter = OpenRewriteFormatterAdapter(),
    val sourceNavigator: SourceNavigator = SourceNavigationService(),
    val definitionLinkSupport: Boolean = false,
    /**
     * Builds the CodeNarc ruleset resolver from the configured Jenkins pipeline file predicate (test seam). Files that
     * get the Jenkins profile are compiled for CodeNarc with Jenkins' default imports (#2257).
     */
    val codeNarcRulesetResolverFactory: ((java.net.URI) -> Boolean) -> HierarchicalRulesetResolver =
        { isJenkinsPipelineFile ->
            HierarchicalRulesetResolver(
                isJenkinsPipelineFile = isJenkinsPipelineFile,
                jenkinsCompile = AnalysisCompileProfile.JenkinsPipeline(
                    starImports = JenkinsDefaultImports.STAR_IMPORTS,
                    classImports = JenkinsDefaultImports.CLASS_IMPORTS,
                ),
            )
        },
)

class GroovyTextDocumentService(
    private val coroutineScope: CoroutineScope,
    private val compilationService: GroovyCompilationService,
    options: GroovyTextDocumentServiceOptions = GroovyTextDocumentServiceOptions(),
) : TextDocumentService {

    private val serverConfiguration = SharedValue(options.serverConfiguration)

    init {
        compilationService.updateServerConfiguration(options.serverConfiguration)
    }
    private val client: () -> LanguageClient? = options.client
    private val documentAnalysisSupported: () -> Boolean = options.documentAnalysisSupported
    private val documentAnalysisSession: (URI) -> String? = options.documentAnalysisSession
    private val documentProvider: DocumentProvider = options.documentProvider ?: compilationService.documents
    private val formatter: Formatter = options.formatter
    private val sourceNavigator: SourceNavigator = options.sourceNavigator
    private val codeNarcRulesetResolverFactory = options.codeNarcRulesetResolverFactory

    /** The resolver behind the open documents' CodeNarc provider, so [reloadCodeNarcRulesets] can clear its caches. */
    private val codeNarcRulesetResolver = SharedValue<HierarchicalRulesetResolver?>(null)

    /*
     * The client's capabilities below are plain fields. The constructor sets [definitionLinkSupport]'s initial value,
     * and initialize sets each one on the LSP4J listener thread before that thread dispatches any request. They are
     * read by request handlers on that thread (documentSymbol reads its flag before launching) or in coroutines those
     * handlers launch, and a launch publishes them to its coroutine.
     */
    private var definitionLinkSupport = options.definitionLinkSupport

    // Read once from the client's initialize capabilities; see updateLabelDetailsSupport.
    private var labelDetailsSupport = false

    private var snippetSupport = false

    // LSP: a client that does not say it renders `DocumentSymbol` trees gets flat `SymbolInformation`.
    private var hierarchicalDocumentSymbolSupport = false

    private val logger = KotlinLogging.logger {}

    /** Providers are built per request; this keeps unchanged workspace files cached across rename checks. */
    private val renameDiskText = WorkspaceTextCache()
    internal val renameWalks = WorkspaceWalkCache()

    /**
     * Folders the client opened: the single source for rename and for Jenkins file patterns containing `/`, which
     * match relative to the innermost folder containing the file. A plain field, like the client capabilities above:
     * set by initialize on the listener thread before any request, and read by the requests and the startup work
     * that follow.
     */
    internal var workspaceFolders: List<Path> = emptyList()
        private set

    /**
     * Folders the client opened. The server does not declare workspace-folder change support, so these are fixed
     * at initialize; rename checks every one of them for other uses of a symbol, not just the first.
     */
    fun updateWorkspaceFolders(folders: List<Path>) {
        workspaceFolders = folders
        renameWalks.invalidate()
    }

    /** Called on any watched-file event: the directory walk behind rename checks may be out of date. */
    fun invalidateWorkspaceFiles() = renameWalks.invalidate()

    /** Whether the client renders `CompletionItem.labelDetails` (LSP 3.17), from its initialize capabilities. */
    fun updateLabelDetailsSupport(supported: Boolean) {
        labelDetailsSupport = supported
    }

    /** Whether the client renders nested `DocumentSymbol`s, from its initialize capabilities. */
    fun updateHierarchicalDocumentSymbolSupport(supported: Boolean) {
        hierarchicalDocumentSymbolSupport = supported
    }

    fun updateSnippetSupport(supported: Boolean) {
        snippetSupport = supported
    }

    fun updateDefinitionLinkSupport(supported: Boolean) {
        definitionLinkSupport = supported
        logger.info { "Definition link support set to $supported" }
    }

    // Initialization and configuration changes share this monitor so a newly initialized
    // orchestrator cannot retain a configuration superseded while it was being constructed.
    private val diagnosticsOrchestratorDelegate = lazy(this) {
        val configuration = serverConfiguration.value
        DiagnosticsOrchestrator(
            coroutineScope = coroutineScope,
            compilationService = compilationService,
            diagnosticsService = createEditorDiagnosticsService(configuration),
            documentProvider = documentProvider,
            serverConfiguration = configuration,
            client = client,
            documentAnalysisSupported = documentAnalysisSupported,
        )
    }
    private val diagnosticsOrchestrator by diagnosticsOrchestratorDelegate

    @Synchronized
    fun updateConfiguration(configuration: ServerConfiguration) {
        serverConfiguration.set(configuration)
        compilationService.updateServerConfiguration(configuration)
        if (diagnosticsOrchestratorDelegate.isInitialized()) {
            diagnosticsOrchestrator.updateConfiguration(configuration, createEditorDiagnosticsService(configuration))
        }
    }

    /**
     * The diagnostics service for open documents. Its CodeNarc resolver becomes the one [reloadCodeNarcRulesets]
     * clears. Only the orchestrator's initializer and [updateConfiguration] call this, both under this object's
     * monitor, so the recorded resolver is always the one behind the orchestrator's latest service.
     */
    private fun createEditorDiagnosticsService(configuration: ServerConfiguration): DiagnosticsService =
        createRequestDiagnosticsService(configuration, recordResolver = codeNarcRulesetResolver::set)

    // Jenkins pipeline files get the Jenkins profile, the workspace's other sources their own (#1236).
    private fun createCodeNarcRulesetResolver(configuration: ServerConfiguration, patternRoots: WorkspaceRoots) =
        codeNarcRulesetResolverFactory(
            jenkinsPipelineFilePredicate(configuration.jenkinsConfig.filePatterns, patternRoots),
        )

    /**
     * A diagnostics service built against the workspace root and folders at the time of the call. [recordResolver]
     * receives its CodeNarc resolver once the service exists.
     */
    private fun createRequestDiagnosticsService(
        configuration: ServerConfiguration,
        recordResolver: (HierarchicalRulesetResolver) -> Unit = {},
    ): DiagnosticsService {
        val workspaceRoot = compilationService.workspaceManager.getWorkspaceRoot()
        val patternRoots = jenkinsPatternRoots(workspaceFolders, workspaceRoot)
        val rulesetResolver = createCodeNarcRulesetResolver(configuration, patternRoots)
        return createDiagnosticsService(configuration, rulesetResolver, workspaceRoot, patternRoots).also {
            recordResolver(rulesetResolver)
        }
    }

    /**
     * Builds a DiagnosticsService with the configured providers and CodeNarc behind [rulesetResolver]. It has no
     * side effects: whoever owns the service decides whether reloads reach its resolver.
     */
    private fun createDiagnosticsService(
        serverConfiguration: ServerConfiguration,
        rulesetResolver: HierarchicalRulesetResolver,
        workspaceRoot: Path?,
        patternRoots: WorkspaceRoots,
    ): DiagnosticsService {
        val workspaceContext = WorkspaceConfiguration(workspaceRoot, serverConfiguration)

        val providers = buildList {
            val codeNarcProvider = CodeNarcDiagnosticProvider(workspaceContext, rulesetResolver = rulesetResolver)
            val codeNarcAdapter = DiagnosticProviderAdapter(
                delegate = codeNarcProvider,
                id = "codenarc",
                enabledByDefault = serverConfiguration.codeNarcEnabled,
            )
            add(codeNarcAdapter)

            val customRulesProvider = CustomRulesProvider(
                rules = BuiltinRules.getAllRules(),
                compilationService = compilationService,
                ruleConfig = serverConfiguration.diagnosticRuleConfig,
                configuration = serverConfiguration,
                patternRoots = patternRoots,
            )
            add(customRulesProvider)

            // Unused import detection with DiagnosticTag.Unnecessary for IDE dimming
            val unusedImportProvider = UnusedImportDiagnosticProvider(compilationService)
            add(unusedImportProvider)
        }

        val config = serverConfiguration.diagnosticConfig

        return DiagnosticsService(providers, config)
    }

    // Type definition provider - created lazily
    private val typeDefinitionProvider by lazy {
        TypeDefinitionProvider(
            semanticResolver = semanticTypeResolver,
            contextProvider = { uri -> compilationService.createContextWithSource(uri) },
            compilationService = compilationService,
        )
    }

    private val signatureHelpProvider by lazy {
        SignatureHelpProvider(
            compilationService = compilationService,
            documentProvider = documentProvider,
            semanticResolver = semanticTypeResolver,
        )
    }

    private val formattingService by lazy {
        GroovyFormattingService(formatter, documentProvider, client)
    }

    private val codeActionProvider by lazy {
        CodeActionProvider(compilationService, documentProvider, formatter, documentAnalysisSupported)
    }

    // Source navigation service for go-to-definition on JARs
    // Typed as SourceNavigator interface for testability
    // Configured via constructor now

    private val testCodeLensProvider by lazy {
        TestCodeLensProvider(compilationService)
    }

    private val documentHighlightProvider by lazy {
        DocumentHighlightProvider(compilationService)
    }

    private val selectionRangeProvider by lazy {
        SelectionRangeProvider(compilationService, documentProvider)
    }

    private val foldingRangeHandler by lazy {
        FoldingRangeRequestHandler(compilationService, documentProvider)
    }

    private val callHierarchyProvider by lazy {
        CallHierarchyProvider(compilationService)
    }

    private val semanticTypeResolver by lazy {
        SemanticTypeResolver(
            compilationService.classpathService.getTypeSolver(),
            compilationService.getWorkspaceSymbolIndex(),
        )
    }

    private val inlayHintsProvider by lazy {
        InlayHintsProvider(compilationService, semanticTypeResolver)
    }

    private val semanticTokensHandler by lazy {
        SemanticTokensHandler(compilationService, documentProvider)
    }

    private val crossFileOperationsHandler by lazy {
        CrossFileOperationsHandler(
            compilationService = compilationService,
            documentProvider = documentProvider,
            sourceNavigator = sourceNavigator,
            definitionLinkSupport = { definitionLinkSupport },
            clientTelemetry = { event -> client()?.telemetryEvent(event) },
        )
    }

    override fun prepareCallHierarchy(params: CallHierarchyPrepareParams): CompletableFuture<List<CallHierarchyItem>> =
        coroutineScope.future {
            logger.debug { "Prepare call hierarchy requested for ${params.textDocument.uri}" }
            val uri = URI.create(params.textDocument.uri)

            compilationService.ensureCompiled(uri)

            callHierarchyProvider.prepareCallHierarchy(params)
        }

    override fun callHierarchyIncomingCalls(
        params: CallHierarchyIncomingCallsParams,
    ): CompletableFuture<List<CallHierarchyIncomingCall>> = coroutineScope.future {
        logger.debug { "Incoming calls requested for ${params.item.name}" }
        callHierarchyProvider.incomingCalls(params)
    }

    override fun callHierarchyOutgoingCalls(
        params: CallHierarchyOutgoingCallsParams,
    ): CompletableFuture<List<CallHierarchyOutgoingCall>> = coroutineScope.future {
        logger.debug { "Outgoing calls requested for ${params.item.name}" }
        callHierarchyProvider.outgoingCalls(params)
    }

    override fun signatureHelp(params: SignatureHelpParams): CompletableFuture<SignatureHelp> = coroutineScope.future {
        logger.debug {
            "Signature help requested for ${params.textDocument.uri} at " +
                "${params.position.line}:${params.position.character}"
        }
        signatureHelpProvider.provideSignatureHelp(params.textDocument.uri, params.position)
    }

    private suspend fun ensureCompiledOrCompileNow(uri: URI): CompilationResult? {
        compilationService.ensureCompiled(uri)?.let { return it }

        // NOTE: Heuristic / tradeoff:
        // The language client can send definition/references requests immediately after didOpen/didChange.
        // Our diagnostics pipeline compiles asynchronously, and there is a small window where compilation
        // hasn't started yet (so ensureCompiled returns null). We compile on-demand using the in-memory
        // document text to make these requests deterministic and avoid flaky e2e behavior.
        // TODO(#564): Pre-register compilation jobs synchronously on didOpen/didChange
        //   so ensureCompiled never returns null.
        //   See: https://github.com/albertocavalcante/gvy/issues/564
        // One captured snapshot, compiled under the shared retirement policy (no raw cancellation escapes).
        val snapshot = documentProvider.getSnapshot(uri) ?: return null
        return compilationService.ensureCompiled(uri, snapshot)
    }

    override fun didOpen(params: DidOpenTextDocumentParams) {
        logger.info { "Document opened: ${params.textDocument.uri}" }
        val uri = URI.create(params.textDocument.uri)
        val content = params.textDocument.text
        // Fence work of the previous lifecycle before the buffer becomes visible to it.
        compilationService.onDocumentOpened(uri)
        documentProvider.put(
            uri,
            content,
            DocumentVersion.of(params.textDocument.version),
            documentAnalysisSession(uri),
        )
        diagnosticsOrchestrator.documentChanged(uri)

        diagnosticsOrchestrator.trigger(uri, content)
        diagnosticsOrchestrator.refreshAll(setOf(uri))
    }

    override fun didChange(params: DidChangeTextDocumentParams) {
        logger.debug { "Document changed: ${params.textDocument.uri}" }

        // We advertise full synchronization: a ranged change must never replace the whole buffer.
        if (params.contentChanges.any { it.range != null }) {
            logger.warn { "Ignoring ranged change for full-sync document: ${params.textDocument.uri}" }
            return
        }
        val version = DocumentVersion.ofOrNull(params.textDocument.version) ?: return
        val uri = URI.create(params.textDocument.uri)
        val snapshot = documentProvider.update(uri, params.contentChanges.lastOrNull()?.text, version) ?: return
        compilationService.onCompletionInputChanged()
        diagnosticsOrchestrator.documentChanged(uri)

        // Even a version-only update retires the previous snapshot's diagnostic publication.
        diagnosticsOrchestrator.trigger(uri, snapshot.content, debounce = true)
        diagnosticsOrchestrator.refreshAll(setOf(uri), debounce = true)
    }

    override fun didClose(params: DidCloseTextDocumentParams) {
        logger.info { "Document closed: ${params.textDocument.uri}" }
        val uri = URI.create(params.textDocument.uri)
        codeActionProvider.forgetDocument(uri)
        try {
            diagnosticsOrchestrator.close(uri)
        } finally {
            // A disconnected client must not prevent restoring disk-backed index state after close.
            // A reentrant reopen retires this close, including its cleanup of untitled-buffer indices:
            // the refresh owns only the generation this close started.
            val shadowedListed = compilationService.onShadowingDocumentClosed(uri)
            compilationService.onClosedSourceChanged(uri)?.let { closed ->
                diagnosticsOrchestrator.refreshAll(setOf(shadowedListed ?: uri))
                if (shadowedListed != null) {
                    // Opened under another spelling than the listed one (#1446): the listed copy stands for the
                    // file again, so this spelling's facts go rather than being rebuilt from the same disk file.
                    // Dropped here, on the notification thread, so a reopen that follows cannot lose its own.
                    compilationService.invalidateCache(uri)
                } else {
                    coroutineScope.launch {
                        compilationService.symbolIndexingService.refreshAfterClose(uri, closed)
                        compilationService.refreshSemanticFromDisk(listOf(uri))
                    }
                }
            }
        }
    }

    override fun didSave(params: DidSaveTextDocumentParams) {
        logger.debug { "Document saved: ${params.textDocument.uri}" }
        val uri = URI.create(params.textDocument.uri)
        val snapshot = documentProvider.getSnapshot(uri) ?: return
        diagnosticsOrchestrator.trigger(uri, snapshot.content)
    }

    /**
     * Best-effort diagnostics for a file, capped at `maxNumberOfProblems`. A compilation that did not complete still
     * yields its parser diagnostics, and provider failures appear only as notices. Callers that must know whether the
     * analysis was complete use [diagnoseResult].
     */
    suspend fun diagnose(uri: URI, content: String): List<Diagnostic> {
        // One immutable configuration applies throughout this request.
        val configuration = serverConfiguration.value
        // Its own resolver, not recorded: a reload clears the editor's resolver, and this one ends with the call.
        val diagnosticsService = createRequestDiagnosticsService(configuration)
        val result = compilationService.compile(uri, content)
        val extraDiagnostics = diagnosticsService.getDiagnostics(uri, content)
        return (parserDiagnostics(configuration, result) + extraDiagnostics)
            .take(configuration.maxNumberOfProblems.coerceAtLeast(0))
    }

    /**
     * Complete diagnostics for the CLI `check` command: every diagnostic, uncapped, with provider failures retained.
     * A compilation that did not complete cannot establish the analysis, so it throws [IllegalStateException]; a
     * compiled source that differs from [content] throws [IllegalArgumentException].
     */
    suspend fun diagnoseResult(uri: URI, content: String): DiagnosticsCollectionResult {
        // One immutable configuration applies throughout this request.
        val configuration = serverConfiguration.value
        // Its own resolver, not recorded: a reload clears the editor's resolver, and this one ends with the call.
        val diagnosticsService = createRequestDiagnosticsService(configuration)
        val result = compilationService.compile(uri, content)
        check(result.parseCompleted) {
            "Compilation did not complete: ${result.diagnostics.joinToString { it.message }}"
        }
        val collected = diagnosticsService.collectDiagnostics(uri, content, result)
        return collected.copy(diagnostics = parserDiagnostics(configuration, result) + collected.diagnostics)
    }

    private fun parserDiagnostics(configuration: ServerConfiguration, result: CompilationResult): List<Diagnostic> {
        val parserEnabled = configuration.diagnosticConfig.isProviderEnabled("parser", enabledByDefault = true)
        return if (parserEnabled) result.diagnostics else emptyList()
    }

    fun refreshOpenDocuments(changedSources: Set<URI>? = null) {
        if (changedSources == null || diagnosticsOrchestratorDelegate.isInitialized()) {
            diagnosticsOrchestrator.refreshAll(changedSources)
        }
    }

    override fun completion(params: CompletionParams): CompletableFuture<Either<List<CompletionItem>, CompletionList>> {
        val request = runCatching { CompletionRequest(params, documentProvider, compilationService) }
        return coroutineScope.future {
            val items = request.getOrThrow().items(semanticTypeResolver)
            Either.forLeft(items.forClient(labelDetailsSupport, snippetSupport))
        }
    }

    override fun resolveCompletionItem(unresolved: CompletionItem): CompletableFuture<CompletionItem> =
        CompletableFuture.completedFuture(unresolved)

    private val hoverRequestHandler by lazy {
        HoverRequestHandler(compilationService, documentProvider)
    }

    override fun hover(params: HoverParams): CompletableFuture<Hover?> = coroutineScope.future {
        hoverRequestHandler.getHover(params)
    }

    override fun definition(params: DefinitionParams): CompletableFuture<Either<List<Location>, List<LocationLink>>> =
        coroutineScope.future {
            crossFileOperationsHandler.getDefinitions(params.textDocument.uri, params.position)
        }

    override fun references(params: ReferenceParams): CompletableFuture<List<Location>> = coroutineScope.future {
        crossFileOperationsHandler.getReferences(
            params.textDocument.uri,
            params.position,
            params.context.isIncludeDeclaration,
        )
    }

    override fun typeDefinition(
        params: TypeDefinitionParams,
    ): CompletableFuture<Either<List<Location>, List<LocationLink>>> = coroutineScope.future {
        logger.debug {
            "Type definition requested for ${params.textDocument.uri} at " +
                "${params.position.line}:${params.position.character}"
        }
        // Like its siblings: a client cancel reaches the coroutine, and cancellation is never an empty answer.
        val locations = typeDefinitionProvider.typeDefinitions(params)
        logger.debug { "Found ${locations.size} type definitions" }
        Either.forLeft(locations)
    }

    override fun implementation(
        params: ImplementationParams,
    ): CompletableFuture<Either<List<Location>, List<LocationLink>>> = coroutineScope.future {
        crossFileOperationsHandler.getImplementations(params.textDocument.uri, params.position)
    }

    override fun documentHighlight(params: DocumentHighlightParams): CompletableFuture<List<DocumentHighlight>> =
        coroutineScope.future {
            logger.debug {
                "Document highlight requested for ${params.textDocument.uri} at " +
                    "${params.position.line}:${params.position.character}"
            }

            try {
                val uri = URI.create(params.textDocument.uri)
                val compilationResult = ensureCompiledOrCompileNow(uri)
                if (compilationResult == null) {
                    logger.warn { "Document $uri not compiled, cannot provide highlights" }
                    return@future emptyList()
                }

                val highlights = documentHighlightProvider.provideHighlights(
                    params.textDocument.uri,
                    params.position,
                )

                logger.debug { "Found ${highlights.size} highlights" }
                highlights
            } catch (e: Exception) {
                rethrowIfCancellationOrError(e) // a cancelled request ends cancelled, not with no highlights
                when (e) {
                    is IllegalArgumentException -> logger.error(e) { "Invalid arguments finding highlights" }
                    is IllegalStateException -> logger.error(e) { "Invalid state finding highlights" }
                    else -> logger.error(e) { "Unexpected error finding highlights" }
                }
                emptyList()
            }
        }

    override fun documentSymbol(
        params: DocumentSymbolParams,
    ): CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> {
        val request = runCatching {
            val uriText = params.textDocument.uri
            val uri = URI.create(uriText)
            val source = compilationService.captureSnapshotSource(uri)
            Triple(uriText, source, documentProvider.getSnapshot(uri))
        }
        val hierarchical = hierarchicalDocumentSymbolSupport
        return coroutineScope.future {
            val (uriText, source, original) = request.getOrThrow()
            val uri = source.uri
            if (documentProvider !== compilationService.documents || source.buffer?.snapshot !== original) {
                throw ResponseErrorException(
                    ResponseError(ResponseErrorCode.ContentModified, "Document changed during symbol discovery", null),
                )
            }
            val render: (List<DocumentSymbol>) -> List<Either<SymbolInformation, DocumentSymbol>> = { outline ->
                if (hierarchical) {
                    outline.map { Either.forRight<SymbolInformation, DocumentSymbol>(it) }
                } else {
                    flattenOutline(uriText, outline).map { Either.forLeft<SymbolInformation, DocumentSymbol>(it) }
                }
            }
            val query: suspend (CompiledDocumentSnapshot) ->
            List<Either<SymbolInformation, DocumentSymbol>> = { held ->
                val symbols = SymbolIndex().buildFromVisitor(held.parseResult.astModel).getSymbols(uri)
                render(buildDocumentOutline(symbols, TextIndex(held.sourceText)))
            }
            val result = compilationService.querySymbolsWithStartupRetry(
                source,
                Phases.CANONICALIZATION,
                if (source.buffer == null) ParseMode.MINIMAL else ParseMode.WORKSPACE,
                verifiedQuery = { render(it) },
                query = query,
            )
            when (result) {
                is SnapshotQuery.Answer -> result.value
                SnapshotQuery.Missing -> emptyList()
                SnapshotQuery.Stale -> throw ResponseErrorException(
                    ResponseError(ResponseErrorCode.ContentModified, "Document changed during symbol discovery", null),
                )
                is SnapshotQuery.Failure -> throw result.cause
            }
        }
    }

    override fun formatting(params: DocumentFormattingParams): CompletableFuture<List<TextEdit>> =
        coroutineScope.future {
            formattingService.format(params)
        }

    override fun prepareRename(
        params: PrepareRenameParams,
    ): CompletableFuture<Either3<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>?> = coroutineScope.future {
        RenameProvider(
            compilationService,
            documentProvider,
            renameDiskText,
            extraRoots = { workspaceFolders },
            walks = renameWalks,
        )
            .providePrepareRename(params.textDocument.uri, params.position)
            ?.let { Either3.forSecond<Range, PrepareRenameResult, PrepareRenameDefaultBehavior>(it) }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun rename(params: RenameParams): CompletableFuture<WorkspaceEdit> = coroutineScope.future {
        logger.debug {
            "Rename requested for ${params.textDocument.uri} at " +
                "${params.position.line}:${params.position.character} to '${params.newName}'"
        }

        try {
            val renameProvider = RenameProvider(
                compilationService,
                documentProvider,
                renameDiskText,
                extraRoots = { workspaceFolders },
                walks = renameWalks,
            )
            renameProvider.provideRename(
                params.textDocument.uri,
                params.position,
                params.newName,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: RenameRefusedException) {
            logger.info { "Rename refused: ${e.message}" }
            throw e
        } catch (e: ResponseErrorException) {
            logger.error { "Rename failed: ${e.message}" }
            throw e
        } catch (e: IllegalArgumentException) {
            logger.error(e) { "Invalid arguments for rename" }
            throw ResponseErrorException(
                ResponseError(
                    ResponseErrorCode.InvalidParams,
                    e.message ?: "Invalid arguments for rename",
                    null,
                ),
            )
        } catch (e: Exception) {
            logger.error(e) { "Unexpected error during rename" }
            throw ResponseErrorException(
                ResponseError(
                    ResponseErrorCode.InternalError,
                    e.message ?: "Unexpected error during rename",
                    null,
                ),
            )
        }
    }

    override fun codeAction(params: CodeActionParams): CompletableFuture<List<Either<Command, CodeAction>>> =
        coroutineScope.future {
            logger.debug {
                "Code action requested for ${params.textDocument.uri} at " +
                    "${params.range.start.line}:${params.range.start.character}"
            }

            val actions = codeActionProvider.provideCodeActions(params)
            logger.debug { "Returning ${actions.size} code actions" }

            actions.map { Either.forRight<Command, CodeAction>(it) }
        }

    override fun codeLens(params: CodeLensParams): CompletableFuture<List<CodeLens>> {
        val request = runCatching {
            val uri = URI.create(params.textDocument.uri)
            val source = compilationService.captureSnapshotSource(uri)
            Triple(source, documentProvider.getSnapshot(uri), testCodeLensProvider.captureDetectors())
        }
        return coroutineScope.future {
            val (source, original, detectors) = request.getOrThrow()
            val uri = source.uri
            if (documentProvider !== compilationService.documents || source.buffer?.snapshot !== original) {
                throw ResponseErrorException(
                    ResponseError(
                        ResponseErrorCode.ContentModified,
                        "Document changed during code lens discovery",
                        null,
                    ),
                )
            }
            val query: suspend (CompiledDocumentSnapshot) ->
            List<CodeLens> = { held ->
                val parsed = held.parseResult
                val testLenses = testCodeLensProvider.provideCodeLenses(uri, held, detectors)
                val executionLenses = executionCodeLenses(uri, parsed.ast)
                requireCurrentTestDetectors(detectors)
                testLenses + executionLenses
            }
            val result = compilationService.queryCapturedSnapshot(
                source,
                Phases.CANONICALIZATION,
                if (source.buffer == null) ParseMode.MINIMAL else ParseMode.WORKSPACE,
                query = query,
            )
            when (result) {
                is SnapshotQuery.Answer -> {
                    requireCurrentTestDetectors(detectors)
                    currentCoroutineContext().ensureActive()
                    result.value
                }
                SnapshotQuery.Missing -> emptyList()
                SnapshotQuery.Stale -> throw ResponseErrorException(
                    ResponseError(
                        ResponseErrorCode.ContentModified,
                        "Document changed during code lens discovery",
                        null,
                    ),
                )
                is SnapshotQuery.Failure -> throw result.cause
            }
        }
    }

    private fun requireCurrentTestDetectors(
        detectors: List<com.github.albertocavalcante.gvy.testing.api.TestFrameworkDetector>,
    ) {
        if (!testCodeLensProvider.detectorsCurrent(detectors)) {
            throw ResponseErrorException(
                ResponseError(ResponseErrorCode.ContentModified, "Test frameworks changed during discovery", null),
            )
        }
    }

    private fun executionCodeLenses(uri: URI, module: ModuleNode?): List<CodeLens> =
        module?.let { discoverEntryPoints(it) }.orEmpty().map { entry ->
            val position = Position(entry.line, 0)
            CodeLens(
                Range(position, position),
                Command(
                    "$(play) Run File",
                    "groovy.runFile",
                    listOf(mapOf("uri" to uri.toString(), "entryPoint" to entry.id)),
                ),
                null,
            )
        }

    override fun selectionRange(params: SelectionRangeParams): CompletableFuture<List<SelectionRange>?> {
        val request = runCatching { selectionRangeProvider.capture(params) }
        return coroutineScope.future { selectionRangeProvider.provide(request.getOrThrow()) }
    }

    override fun foldingRange(params: FoldingRangeRequestParams): CompletableFuture<List<FoldingRange>> {
        val request = runCatching { foldingRangeHandler.capture(params) }
        return coroutineScope.future { foldingRangeHandler.provide(request.getOrThrow()) }
    }

    override fun inlayHint(params: InlayHintParams): CompletableFuture<List<InlayHint>> = coroutineScope.future {
        logger.debug { "Inlay hints requested for ${params.textDocument.uri}" }
        val uri = URI.create(params.textDocument.uri)

        // TODO(#566): Read dynamic configuration from client settings.
        //  See: https://github.com/albertocavalcante/gvy/issues/566
        val compilationResult = ensureCompiledOrCompileNow(uri)
        if (compilationResult == null) {
            logger.warn { "Document $uri not compiled, cannot provide inlay hints" }
            return@future emptyList()
        }

        inlayHintsProvider.provideInlayHints(params)
    }

    override fun semanticTokensFull(params: SemanticTokensParams): CompletableFuture<SemanticTokens> =
        coroutineScope.future {
            logger.debug { "Semantic tokens requested for ${params.textDocument.uri}" }
            val uri = URI.create(params.textDocument.uri)
            semanticTokensHandler.getSemanticTokens(uri)
        }

    /**
     * Wait for any ongoing diagnostics job for the given URI to complete.
     * This is useful for testing to ensure compilation is done before making assertions.
     */
    suspend fun awaitDiagnostics(uri: URI) {
        diagnosticsOrchestrator.awaitDiagnostics(uri)
    }

    /**
     * Waits until every open buffer has been compiled and indexed, so a workspace-wide query sees the buffers a
     * client has just opened. A buffer that cannot compile is skipped: its failure belongs to its own requests.
     */
    internal suspend fun awaitOpenDocumentsIndexed() {
        documentProvider.getAllUris().forEach { uri ->
            runCatching { compilationService.ensureCompiled(uri) }.onFailure(::rethrowIfCancellationOrError)
        }
    }

    /** Returns the retained terminal analysis for the current buffer, including provider failures. */
    internal suspend fun awaitCurrentDiagnostics(uri: URI, version: Int? = null): DiagnosticsRunResult =
        diagnosticsOrchestrator.awaitCurrentDiagnostics(uri, version)

    /**
     * Notifies that CodeNarc rulesets should be reloaded: clears the resolver's cached project detection and default
     * rulesets. Called when .codenarc files change; should be followed by rerunDiagnosticsOnOpenFiles().
     */
    fun reloadCodeNarcRulesets() {
        logger.info { "CodeNarc ruleset reload requested" }
        // Clears the cached project detection and default rulesets; workspace ruleset files are read per analysis.
        codeNarcRulesetResolver.value?.reloadRulesets()
        diagnosticsOrchestrator.invalidateWorkspaceConfiguration()
    }

    /**
     * Re-runs diagnostics on all currently open files.
     * Called after configuration changes that affect diagnostics.
     */
    fun rerunDiagnosticsOnOpenFiles() {
        logger.info { "Re-running diagnostics on open files" }
        documentProvider.getAllUris().forEach { uri ->
            val content = documentProvider.get(uri)
            if (content != null) {
                diagnosticsOrchestrator.trigger(uri, content)
            }
        }
    }
}

/**
 * The CodeNarc resolver's Jenkins pipeline predicate: [patterns], with patterns containing `/` matched relative to
 * the innermost of [patternRoots] that contains the file, the folders the diagnostics service was built with.
 * Without a folder those patterns never match.
 */
internal fun jenkinsPipelineFilePredicate(patterns: List<String>, patternRoots: WorkspaceRoots): (URI) -> Boolean {
    val detector = JenkinsFileDetector(patterns)
    return { uri -> detector.isJenkinsFile(uri, patternRoots) }
}

/**
 * The folders Jenkins file patterns containing `/` match against: every folder the client opened, plus the startup
 * [workspaceRoot], which a client that sends only a root URI has no folder for.
 */
private fun jenkinsPatternRoots(workspaceFolders: List<Path>, workspaceRoot: Path?): WorkspaceRoots =
    WorkspaceRoots(workspaceFolders + listOfNotNull(workspaceRoot))

/** Capture before dispatch. Only an unchanged buffer can retry after startup publishes its model. */
private class CompletionRequest(
    params: CompletionParams,
    private val documents: DocumentProvider,
    private val service: GroovyCompilationService,
) {
    private val line = params.position.line
    private val character = params.position.character
    private val original = URI.create(params.textDocument.uri).let { requested ->
        // Some clients append /Jenkinsfile to a workspace URI that already ends in a slash.
        val localFile = requested.scheme == "file" && requested.authority == null
        val uri = if (localFile && documents.getSnapshot(requested) == null &&
            ".." !in requested.rawPath.orEmpty().split('/')
        ) {
            requested.normalize().takeIf { documents.getSnapshot(it) != null } ?: requested
        } else {
            requested
        }
        service.captureSnapshotSource(uri)
    }

    // An edit between capture and dispatch must compare against the original buffer.
    private val snapshot = if (documents === service.documents) {
        original.buffer?.snapshot
    } else {
        documents.getSnapshot(original.uri)
    }

    suspend fun items(resolver: SemanticTypeResolver): List<CompletionItem> {
        val items = attempt(original, resolver)
        if (items != null) return items
        val fresh = service.startupReplacement(original)
        return fresh?.let { attempt(it, resolver) } ?: fallback()
    }

    /** During typing, only context-free suggestions survive an edit to the same open buffer. */
    private suspend fun fallback(): List<CompletionItem> {
        currentCoroutineContext().ensureActive()
        val current = documents.getBuffer(original.uri) ?: return emptyList()
        return if (current.incarnation === original.buffer?.incarnation && current.snapshot !== snapshot) {
            CompletionProvider.getBasicCompletions()
        } else {
            emptyList()
        }
    }

    private suspend fun attempt(source: SnapshotSource, resolver: SemanticTypeResolver): List<CompletionItem>? {
        currentCoroutineContext().ensureActive()
        if (!source.isCurrent() || documents.getSnapshot(source.uri) !== snapshot) return null
        val items = try {
            CompletionProvider.getContextualCompletions(
                source.uri.toString(),
                line,
                character,
                service,
                resolver,
                snapshot?.content.orEmpty(),
            )
        } catch (error: ResponseErrorException) {
            if (error.responseError.code != ResponseErrorCode.ContentModified.value) throw error
            return null
        }
        currentCoroutineContext().ensureActive()
        return items.takeIf { source.isCurrent() && documents.getSnapshot(source.uri) === snapshot }
    }
}
