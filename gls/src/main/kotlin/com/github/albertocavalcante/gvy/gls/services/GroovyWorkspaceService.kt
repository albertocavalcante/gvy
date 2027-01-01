// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.gls.Version
import com.github.albertocavalcante.gvy.gls.compilation.ClasspathRestamper
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.SymbolIndexingService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.providers.symbols.searchWorkspaceSymbols
import com.github.albertocavalcante.gvy.gls.transport.lsp4j.configurationPatch
import com.github.albertocavalcante.gvy.gls.utils.isScannedUnder
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionResolver
import com.github.albertocavalcante.gvy.gls.worker.WorkerFeature
import com.github.albertocavalcante.gvy.gls.worker.WorkerRouter
import com.github.albertocavalcante.gvy.gls.worker.WorkerRouterFactory
import com.github.albertocavalcante.gvy.gls.worker.defaultWorkerDescriptors
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.onClosed
import kotlinx.coroutines.future.future
import kotlinx.coroutines.launch
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.WorkspaceSymbol
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

/**
 * Handles all workspace related LSP operations.
 */
@Suppress("LongParameterList") // all but the first three are defaulted collaborators and test seams
class GroovyWorkspaceService(
    private val compilationService: GroovyCompilationService,
    private val symbolIndexer: SymbolIndexingService,
    private val coroutineScope: CoroutineScope,
    private val textDocumentService: GroovyTextDocumentService? = null,
    private val workerRouter: WorkerRouter = WorkerRouter(defaultWorkerDescriptors()),
    sourceChangeDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Told of every watched path, before any filtering: build output under a classpath directory counts (#1364). */
    private val classpathRestamper: ClasspathRestamper? = null,
    private val onBuildFilesChanged: (List<Path>) -> Unit = {},
) : WorkspaceService {

    private val logger = KotlinLogging.logger {}
    private var currentSettings: Map<String, Any> = emptyMap()
    private var currentConfiguration = ServerConfiguration()

    /**
     * Source and folder events, applied one notification at a time in arrival order, off the LSP notification
     * thread: a folder event can walk a whole subtree (#1424). A later notification never overtakes an earlier one.
     * The consumer ends with [coroutineScope]; batches still queued at shutdown are dropped. If an [Error] ends it
     * early, the queue is closed with that cause, so every later notification logs what it dropped.
     */
    private val sourceChanges = Channel<List<FileEvent>>(Channel.UNLIMITED)

    /**
     * Background indexing and semantic-refresh batches, drained strictly in arrival order so a later Deleted
     * notification can never be overtaken by an earlier Created/Changed indexing job.
     */
    private val sourceIndexBatches = Channel<List<URI>>(Channel.UNLIMITED)

    init {
        val consumer = coroutineScope.launch(sourceChangeDispatcher) {
            for (firstBatch in sourceChanges) {
                val drained = ArrayList<FileEvent>(firstBatch)
                while (true) {
                    val next = sourceChanges.tryReceive().getOrNull() ?: break
                    drained.addAll(next)
                }
                val batches = coalesceFileEventBatches(drained)
                for (batch in batches) {
                    // One failed notification must not stop the queue for every later one.
                    runCatching { handleSourceFileChanges(batch) }.onFailure { failure ->
                        rethrowIfCancellationOrError(failure)
                        logger.warn(failure) { "Failed to apply ${batch.size} watched source changes" }
                    }
                }
            }
        }
        consumer.invokeOnCompletion { cause ->
            sourceChanges.close(cause)
            if (cause != null && cause !is CancellationException) {
                logger.error(cause) { "Watched source queue stopped: source changes apply again after a restart" }
            }
        }

        val indexConsumer = coroutineScope.launch {
            for (firstBatch in sourceIndexBatches) {
                val combined = LinkedHashSet<URI>(firstBatch)
                while (true) {
                    val next = sourceIndexBatches.tryReceive().getOrNull() ?: break
                    combined.addAll(next)
                }
                val batch = combined.toList()
                runCatching {
                    val liveUris = if (batch.isEmpty()) {
                        emptyList()
                    } else {
                        val listed = compilationService.workspaceManager.getWorkspaceSourceUris().toSet()
                        batch.filter { it in listed }
                    }
                    if (liveUris.isNotEmpty()) {
                        symbolIndexer.indexAllWorkspaceSources(liveUris)
                    }
                    compilationService.refreshSemanticFromDisk(liveUris)
                }.onFailure { failure ->
                    rethrowIfCancellationOrError(failure)
                    logger.warn(failure) { "Failed to index ${batch.size} watched source changes" }
                }
            }
        }
        indexConsumer.invokeOnCompletion { cause -> sourceIndexBatches.close(cause) }
    }

    companion object {
        const val COMMAND_VERSION = "groovy.version"

        /**
         * Upper bound on `workspace/symbol` results, so one request cannot flood the client. Results are
         * ordered by file URI, so a capped answer omits symbols from the last files.
         */
        internal const val MAX_WORKSPACE_SYMBOLS = 1000

        /** Commands handled by [executeCommand]; advertised via `executeCommandProvider`. */
        val SUPPORTED_COMMANDS: List<String> = listOf(COMMAND_VERSION)
    }

    override fun executeCommand(params: ExecuteCommandParams): CompletableFuture<Any> {
        logger.info { "Executing command: ${params.command}" }
        return when (params.command) {
            COMMAND_VERSION -> CompletableFuture.completedFuture(Version.display)
            else -> {
                logger.warn { "Unknown command: ${params.command}" }
                // Fail the request so clients can tell a missing command from a successful one.
                CompletableFuture.failedFuture(
                    ResponseErrorException(
                        ResponseError(
                            ResponseErrorCode.InvalidParams,
                            "Unknown command: ${params.command}. " +
                                "Supported commands: ${SUPPORTED_COMMANDS.joinToString()}",
                            null,
                        ),
                    ),
                )
            }
        }
    }

    @Synchronized
    internal fun initializeConfiguration(settings: Map<String, Any>) {
        val configuration = ServerConfiguration.fromMap(settings)
        textDocumentService?.updateConfiguration(configuration)
        currentSettings = settings.toMap()
        currentConfiguration = configuration
    }

    @Synchronized
    override fun didChangeConfiguration(params: DidChangeConfigurationParams) {
        val patch = configurationPatch(params.settings) ?: return
        if (patch.isEmpty()) return
        val settings = currentSettings.toMutableMap()
        patch.forEach { (key, value) ->
            if (value == null) settings.remove(key) else settings[key] = value
        }

        logger.info { "Configuration changed, updating Jenkins context if applicable" }
        val newConfig = if (settings == currentSettings) currentConfiguration else ServerConfiguration.fromMap(settings)
        // Update configuration on all active strategies.
        compilationService.workspaceManager.getStrategyRegistry()?.activeStrategies?.forEach { strategy ->
            strategy.updateConfiguration(newConfig)
        }
        compilationService.updateCompilationCacheLimit(newConfig.compilationCacheMaxEntries)
        val dependencies = compilationService.workspaceManager.getDependencyClasspath()
        val versionInfo = GroovyVersionResolver().resolve(dependencies, newConfig.groovyLanguageVersion)
        // FIXME(#3033): startup callbacks can overwrite live worker selection using older settings.
        // Reapply even identical explicit patches so clients can restore the requested selection.
        selectWorker(versionInfo, newConfig)
        // After the selection: this refreshes the open documents, whose target version is the selected one.
        // Preserve the diagnostics generation when the effective configuration has not changed.
        if (newConfig != currentConfiguration) {
            textDocumentService?.updateConfiguration(newConfig)
        }
        currentSettings = settings
        currentConfiguration = newConfig
        logger.info { "Configuration updated for active strategies" }
    }

    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {
        logger.debug { "Watched files changed: ${params.changes?.size ?: 0} changes" }
        onBuildFilesChanged(
            params.changes.orEmpty().mapNotNull { change ->
                uriOf(change.uri)?.let(UriPathConverter::toPath)
            },
        )
        classpathRestamper?.onWatchedPaths(
            params.changes.orEmpty().mapNotNull { change -> uriOf(change.uri)?.let(UriPathConverter::toPath) },
        )

        // A source root's folder watcher reports everything under it; what the scans skip changes nothing.
        val roots = compilationService.workspaceManager.getSourceRoots().map { it.toAbsolutePath().normalize() }
        val relevant = params.changes.orEmpty().filterNot { isSkipped(it.uri, roots) }
        if (relevant.isEmpty()) return
        textDocumentService?.invalidateWorkspaceFiles()

        val changes = relevant.groupBy { classifyFileChange(it.uri) }

        // Handle CodeNarc config changes
        changes[FileType.CODENARC]?.let { _ ->
            logger.info { "CodeNarc config changed, reloading rulesets" }
            textDocumentService?.reloadCodeNarcRulesets()
            // Re-run diagnostics on open files
            textDocumentService?.rerunDiagnosticsOnOpenFiles()
        }

        // Handle GDSL file changes
        val jenkinsCapabilities = compilationService.workspaceManager.getJenkinsCapabilities()
        val shouldReloadGdsl = relevant.any { change ->
            try {
                val uri = URI.create(change.uri)
                jenkinsCapabilities?.isGdslFile(uri) ?: false
            } catch (e: Exception) {
                false
            }
        }

        if (shouldReloadGdsl) {
            logger.info { "GDSL file changed, reloading metadata" }
            jenkinsCapabilities?.reloadGdsl()
        }

        // Handle source file changes for incremental indexing, and folder events under the source roots (#1424).
        // Any other path may be a folder under a source root; only its creation or deletion matters.
        // A closed source's parse is retired now, an in-memory fence, so no reader gets the old parse while the
        // queued work waits: a Changed event, or an atomic save reported as Deleted plus Created. An open buffer
        // keeps its own parse; its Changed event has nothing left to do, its Created or Deleted still moves the list.
        // The parse may be cached under the listed spelling, not the event's (#1440): both are retired.
        val sourceEvents = changes[FileType.SOURCE].orEmpty()
        val listed = listedUris(sourceEvents)
        val queued = sourceEvents.filter { event ->
            val retired = uriOf(event.uri)?.let { uri -> retireClosed(uri, listed[uri]) } ?: false
            event.type != FileChangeType.Changed || retired
        } + changes[FileType.OTHER].orEmpty().filter { it.type != FileChangeType.Changed }
        if (queued.isNotEmpty()) enqueue(queued)

        // Build file notifications were forwarded to DependencyManager before source filtering.
    }

    /**
     * Handles source and folder changes for incremental workspace indexing, one notification at a time.
     * - Created files and folders: join the source list and are indexed
     * - Changed files: Re-index to update symbols
     * - Deleted files and folders: leave the source list and the index
     *
     * Any path may be a folder (a folder named `lib.groovy` too): the source list decides from the disk.
     * A changed file was already retired when its notification arrived; it is retired again here, which also
     * skips it if its buffer was reopened while the batch waited.
     */
    private fun handleSourceFileChanges(changes: List<FileEvent>) {
        val sources = changes.filter { classifyFileChange(it.uri) == FileType.SOURCE }
        val changed = sources.filter { it.type == FileChangeType.Changed }
        // Spelled before the model update, while a deleted file is still listed (#1440).
        val listed = listedUris(sources)

        // One model update and at most one cache clear per notification, however many files it carries.
        val change = compilationService.onWorkspaceSourcesChanged(
            changes.pathsOf(FileChangeType.Created),
            changes.pathsOf(FileChangeType.Deleted),
        )
        if (change.changed) {
            textDocumentService?.rerunDiagnosticsOnOpenFiles()
        } else if (sources.isNotEmpty()) {
            // A changed dependency can repair an open import even when membership did not change.
            val paths = sources.mapNotNull { uriOf(it.uri) }.mapTo(mutableSetOf()) { listed[it] ?: it }
            textDocumentService?.refreshOpenDocuments(paths)
        }

        // Deleted files, and the sources under deleted folders, leave the caches and the index.
        val removed = sources.filter { it.type == FileChangeType.Deleted }.mapNotNull { uriOf(it.uri) }
            .flatMap { uri -> listOfNotNull(uri, listed[uri]) } + change.removed.map { it.toUri() }
        removed.distinct().forEach { uri ->
            compilationService.invalidateCache(uri)
            logger.debug { "Removed deleted file from index: $uri" }
        }

        // Index new and changed files, and the sources found in created folders, in background, each under its
        // listed spelling only: indexing the event's spelling too would list its symbols twice (#1440).
        // Distinct: a source root's folder watcher can repeat an event the file watchers also report.
        val candidates = (sources.filter { it.type == FileChangeType.Created } + changed).mapNotNull { uriOf(it.uri) }
            .map { uri -> uri to (listed[uri] ?: uri) }
            .plus(change.added.map { it.toUri() }.map { uri -> uri to uri })
            .distinctBy { (_, listedUri) -> listedUri }

        // A closed file's cached parse no longer describes it; an open buffer keeps its own. Applied after the
        // notification, so a buffer may have been reopened meanwhile: that file is skipped, as didClose skips it.
        val toIndex = candidates.filter { (uri, listedUri) -> retireClosed(uri, listedUri) }.map { it.second }

        // A deletion alone has nothing to index, but the files that needed the deleted one must follow.
        // Enqueue onto sourceIndexBatches so indexing & semantic refresh run strictly in arrival order
        // without blocking source-model updates on the watcher queue.
        if (toIndex.isNotEmpty() || change.removed.isNotEmpty()) {
            logger.info { "Indexing ${toIndex.size} changed source files" }
            sourceIndexBatches.trySend(toIndex)
        }
    }

    private fun filePath(uri: String): Path? = runCatching { Path.of(URI.create(uri)) }.getOrNull()

    /** The listed spelling of each source event's URI that names one (#1440); a URI already listed maps to itself. */
    private fun listedUris(events: List<FileEvent>): Map<URI, URI> {
        val paths = events.mapNotNull { event ->
            val uri = uriOf(event.uri) ?: return@mapNotNull null
            filePath(event.uri)?.let { uri to it }
        }
        val spellings = compilationService.workspaceManager.listedSpellings(paths.map { it.second })
        return paths.associate { (uri, path) -> uri to (spellings[path]?.toUri() ?: uri) }
    }

    /**
     * Retires the parse of each closed spelling of a changed source: the event's [uri] and its [listed] one (#1440).
     * A spelling open as a buffer keeps its parse, the buffer's; a closed one always describes the disk, so it is
     * retired even while the other spelling is open. Returns whether the listed spelling was retired: only then is
     * there disk work left to queue and index.
     */
    private fun retireClosed(uri: URI, listed: URI?): Boolean {
        val listedUri = listed ?: uri
        // Each spelling is retired separately, not atomically: a compile between them holds a fresh ticket and
        // commits current facts. onClosedSourceChanged re-checks under the fence, so a buffer opened meanwhile is
        // kept, and reports that by returning null.
        val tickets = listOf(uri, listedUri).distinct().associateWith { spelling ->
            compilationService.onClosedSourceChanged(spelling, keepIfUnchanged = false)
        }
        return tickets[listedUri] != null
    }

    private fun uriOf(uri: String): URI? = runCatching { URI.create(uri) }.getOrNull()

    private fun enqueue(batch: List<FileEvent>) {
        sourceChanges.trySend(batch).onClosed { cause ->
            if (cause == null || cause is CancellationException) {
                logger.debug { "Dropped ${batch.size} watched source changes after shutdown" }
            } else {
                logger.error(cause) { "Dropped ${batch.size} watched source changes: the source queue stopped" }
            }
        }
    }

    /** Path checks only, before any disk read: under a source root, inside a directory the source scan skips. */
    private fun isSkipped(uri: String, roots: List<Path>): Boolean {
        val path = filePath(uri)?.toAbsolutePath()?.normalize() ?: return false
        return roots.any { path.startsWith(it) } && !isScannedUnder(path, roots)
    }

    private fun List<FileEvent>.pathsOf(type: FileChangeType): List<Path> =
        filter { it.type == type }.mapNotNull { filePath(it.uri) }

    internal enum class FileType(val exactNames: Set<String> = emptySet(), val suffixes: List<String> = emptyList()) {
        CODENARC(exactNames = setOf(".codenarc", "codenarc.xml", "codenarc.groovy", "codenarc.properties")),
        GDSL(suffixes = listOf(".gdsl")),
        BUILD(
            exactNames = setOf(
                "build.gradle",
                "build.gradle.kts",
                "settings.gradle",
                "settings.gradle.kts",
                "pom.xml",
                "gradle.properties",
            ),
        ),
        SOURCE(suffixes = listOf(".groovy", ".java")),
        OTHER,
        ;

        companion object {
            fun fromPath(path: String): FileType {
                val fileName = path.substringAfterLast('/').substringAfterLast('\\')
                if (fileName.isEmpty()) return OTHER
                return entries.firstOrNull { type ->
                    fileName in type.exactNames || type.suffixes.any { fileName.endsWith(it) }
                } ?: OTHER
            }
        }
    }

    private fun classifyFileChange(uriString: String): FileType {
        val watchedPath = filePath(uriString)?.toAbsolutePath()?.normalize()
        val configuredProperties = resolveConfiguredCodeNarcPropertiesPath(
            explicitPath = synchronized(this) { currentConfiguration.codeNarcPropertiesFile },
            workspaceRoot = compilationService.workspaceManager.getWorkspaceRoot(),
        )
        return if (watchedPath != null && watchedPath == configuredProperties) {
            FileType.CODENARC
        } else {
            runCatching { URI.create(uriString).path }.getOrNull()?.let(FileType::fromPath) ?: FileType.OTHER
        }
    }

    private fun selectWorker(
        info: GroovyVersionInfo,
        config: ServerConfiguration,
        requiredFeatures: Set<WorkerFeature> = emptySet(),
    ) {
        val router = resolveWorkerRouter(config)
        val selected = router.select(info, requiredFeatures)
        // One call for the version and its worker, so a racing selection cannot pair them with another's
        val changed = compilationService.updateGroovySelection(info, selected)
        if (changed) {
            val sourceUris = compilationService.workspaceManager.getWorkspaceSourceUris()
            if (sourceUris.isEmpty()) {
                logger.debug { "No workspace sources to reindex after worker change" }
                return
            }
            logger.info { "Worker changed; reindexing ${sourceUris.size} workspace sources" }
            coroutineScope.launch {
                symbolIndexer.indexAllWorkspaceSources(sourceUris)
                // The worker change cleared the semantic index; rebuild it unless the workspace is too large.
                if (!config.isWorkspaceTooLarge(sourceUris.size)) {
                    compilationService.getWorkspaceCompiler().compileWorkspace()
                }
            }
        }
    }

    private fun resolveWorkerRouter(config: ServerConfiguration): WorkerRouter {
        if (config.workerDescriptors.isEmpty()) {
            return workerRouter
        }
        return WorkerRouterFactory.fromConfig(config)
    }

    override fun symbol(
        params: WorkspaceSymbolParams,
    ): CompletableFuture<Either<List<SymbolInformation>, List<WorkspaceSymbol>>> {
        val query = params.query.orEmpty()
        // The scan may read closed source files from disk, so run it on Dispatchers.IO.
        return coroutineScope.future(Dispatchers.IO) {
            // An open buffer is indexed by its compile, which can still be running right after didOpen (#431).
            textDocumentService?.awaitOpenDocumentsIndexed()
            val results = searchWorkspaceSymbols(
                symbolIndexer.getAllSymbolIndices(),
                query,
                MAX_WORKSPACE_SYMBOLS,
                ::sourceTextOf,
            )
            Either.forLeft<List<SymbolInformation>, List<WorkspaceSymbol>>(results)
        }
    }

    /** The text a symbol range refers to: the compiled buffer if there is one, else the file on disk. */
    private fun sourceTextOf(uri: URI): String? = compilationService.getCompiledSnapshot(uri)?.sourceText
        ?: UriPathConverter.toPath(uri)?.let { path -> runCatching { Files.readString(path) }.getOrNull() }
}

private fun resolveConfiguredCodeNarcPropertiesPath(explicitPath: String?, workspaceRoot: Path?): Path? {
    val trimmed = explicitPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val normalizedRoot = workspaceRoot?.toAbsolutePath()?.normalize()
    return if (trimmed.startsWith("file:", ignoreCase = true)) {
        runCatching { Path.of(URI.create(trimmed)).toAbsolutePath().normalize() }.getOrNull()
    } else {
        runCatching { Path.of(trimmed) }.getOrNull()?.let { candidate ->
            when {
                candidate.isAbsolute -> candidate.toAbsolutePath().normalize()
                normalizedRoot != null -> normalizedRoot.resolve(candidate).normalize()
                    .takeIf { it.startsWith(normalizedRoot) }
                else -> null
            }
        }
    }
}
