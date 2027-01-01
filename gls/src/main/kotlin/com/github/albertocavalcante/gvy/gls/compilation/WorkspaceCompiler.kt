// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.concurrent.OnceFlag
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.config.StartupBudget
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.utils.runSuspendCatching
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.semantics.native.DeclaredClasses
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserSeverity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.codehaus.groovy.control.Phases
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Error encountered during workspace compilation.
 */
data class CompilationError(val uri: URI, val message: String, val phase: String)

/**
 * Result of workspace compilation. It names the files that produced an AST but does not hold the ASTs: each keeps its
 * whole compilation unit alive, so holding every file's would undo the bound on memory (#1571).
 */
data class WorkspaceCompilationResult(val compiled: Set<URI>, val errors: List<CompilationError>, val success: Boolean)

/**
 * Compiles every workspace file with cross-file resolution of types, members and inheritance.
 *
 * Each file gets a compilation unit of its own, holding only the workspace files it refers to, directly or through
 * another (see [WorkspaceReferences]). The cost of a file therefore follows what it uses, not the size of the
 * workspace (#1571).
 *
 * Files compile to SEMANTIC_ANALYSIS, in parallel on Dispatchers.Default, and every successful compile feeds the
 * shared [SemanticIndexer], so cross-file references cover files that were never opened.
 *
 * @param workerSessionManager The worker session manager for executing compilation
 * @param workspaceManager The workspace manager providing workspace sources and configuration
 * @param semanticIndexer The shared owner of the workspace semantic index
 * @param ownership Publication fence shared with the other artifacts of the same files
 * @param symbolIndexer Says which classes each file declares. A source whose current text it has not indexed is
 *   parsed for that instead
 */
class WorkspaceCompiler(
    private val workerSessionManager: WorkerSessionManager,
    private val workspaceManager: WorkspaceManager,
    private val semanticIndexer: SemanticIndexer,
    val dependencyGraph: DependencyGraph = DependencyGraph(),
    private val ownership: ArtifactOwnership = ArtifactOwnership(),
    private val symbolIndexer: SymbolIndexingService? = null,
) {
    private val logger = KotlinLogging.logger {}

    // Set once the eager workspace compile has run: from then on every workspace source has a document.
    private val workspaceCompiled = OnceFlag()

    // What the files held when each document was last brought up to date with the files it needs.
    private val upToDate = SharedValue<WorkspaceSnapshot?>(null)

    // One compile at a time from reading the source list to recording [upToDate]: an overlapping one with an older
    // list could replace newer documents. Neither entry point calls the other, so a holder never waits for itself.
    private val turn = Mutex()

    /**
     * Compiles every workspace file and publishes its semantic document. Sources the symbol index does not have in
     * their current text are indexed first, so the others can find their classes.
     *
     * @return the files that compiled and any errors
     */
    suspend fun compileWorkspace(): WorkspaceCompilationResult = inTurn { checkNotNull(compileAllSources()) }

    /** Declines the whole startup pass before semantic jobs if its initial inputs exceed [budget]. */
    internal suspend fun compileStartup(
        budget: StartupBudget,
        onAdmitted: () -> Unit = {},
    ): WorkspaceCompilationResult? = inTurn { compileAllSources(budget, onAdmitted) }

    private suspend fun compileAllSources(
        budget: StartupBudget? = null,
        onAdmitted: () -> Unit = {},
    ): WorkspaceCompilationResult? {
        val startTime = System.currentTimeMillis()
        logger.info { "Starting workspace compilation" }

        // One workspace model for the whole batch: sources, classpath and roots agree (H1)
        val workspace = workspaceManager.current()
        val workspaceSources = workspace.sources
        logger.info { "Found ${workspaceSources.size} workspace sources to compile" }

        if (workspaceSources.isEmpty()) {
            onAdmitted()
            logger.info { "No workspace sources found, returning empty result" }
            return WorkspaceCompilationResult(
                compiled = emptySet(),
                errors = emptyList(),
                success = true,
            )
        }

        val start = initialSnapshot(workspace, budget) ?: return null
        onAdmitted()
        val compiled = compileFiles(workspaceSources, workspace, start, again = false)
        upToDate.set(compiled.snapshot.without(compiled.stillRefused))
        workspaceCompiled.set()

        val elapsed = System.currentTimeMillis() - startTime
        logger.info {
            "Workspace compilation completed in ${elapsed}ms: " +
                "${compiled.result.compiled.size} files, ${compiled.result.errors.size} errors"
        }

        return compiled.result
    }

    private suspend fun initialSnapshot(workspace: WorkspaceModel, budget: StartupBudget?): WorkspaceSnapshot? {
        val sources = workspace.sources
        // The model can grow between indexing and this serialized turn.
        if (budget != null && sources.size > budget.maxFiles) return null
        symbolIndexer?.indexAllWorkspaceSources(sources.map { it.toUri() })
        val snapshot = references(workspace, known = null)
        // Even a fully connected batch fits when the square of the file count fits.
        if (budget != null && sources.size.toLong() * sources.size > budget.maxEntries &&
            snapshot.references.exceedsStartupBudget(sources, budget.maxEntries)
        ) {
            return null
        }
        return snapshot
    }

    /**
     * Re-derives the semantic documents of [uris] from the files on disk (after a watcher event, or once
     * the editor buffer a file followed is closed).
     *
     * A file that is gone, unreadable, not a `.groovy` source, or never existed (`untitled:`) loses its
     * document. An open file keeps following its buffer, and one whose document already matches the disk
     * is skipped. When files were created or deleted since the last time, the files that need one that changed are
     * compiled too, even with no [uris]: a class may have moved or be gone. When the source set is unchanged and a
     * refreshed file's declarations or supertypes change, closed files that need or needed it are compiled again so
     * cross-file references stay current; a body-only edit recompiles only the edited file (#3205). Without the eager
     * workspace compile (the workspace is over the configured size limit) only files that already have a document are
     * refreshed.
     *
     * Waits for a compile that is already running.
     */
    suspend fun refreshFromDisk(uris: Collection<URI>) = withContext(Dispatchers.IO) {
        // Before its turn, so that a file that is gone loses its document at once.
        val stale = uris.filter(::needsRefresh)
        inTurn {
            // Re-check once it holds [turn]: while waiting, a file may have been refreshed, deleted, or opened.
            compileStale(stale.filter { (workspaceCompiled.isSet || it in semanticIndexer) && needsRefresh(it) })
        }
    }

    private suspend fun compileStale(uris: List<URI>) {
        val changed = uris.map { checkNotNull(UriPathConverter.toPath(it)) }
        val workspace = workspaceManager.current()
        val before = upToDate.value
        val sameSources = before == null || before.sources == workspace.sources.toSet()
        if (changed.isEmpty() && sameSources) return
        val now = references(workspace, before, forceRead = changed.toSet())
        if (before == null || sameSources) {
            val previousDecls = if (before != null) {
                changed.associateWith { semanticIndexer.declarationsOf(it.toUri()) }
            } else {
                emptyMap()
            }
            val pass1 = compileFiles(changed, workspace, now, again = false)
            if (before != null) {
                val dependents = closedDependentsAfterApiChange(
                    changed,
                    workspace,
                    before,
                    pass1,
                    previousDecls,
                )
                val pass2 = if (dependents.isEmpty()) {
                    null
                } else {
                    compileFiles(dependents, workspace, pass1.snapshot, again = true)
                }
                val finalSnapshot = (pass2?.snapshot ?: pass1.snapshot)
                    .without(pass1.stillRefused + pass2?.stillRefused.orEmpty())
                upToDate.set(finalSnapshot)
            }
        } else {
            val closed = workspace.sources.filterNot { semanticIndexer.followsBuffer(it.toUri()) }
            val compiled = compileFiles(
                (changed + now.outdatedSince(before, closed)).distinct(),
                workspace,
                now,
                again = true,
            )
            upToDate.set(compiled.snapshot.without(compiled.stillRefused))
        }
    }

    private fun closedDependentsAfterApiChange(
        changed: List<Path>,
        workspace: WorkspaceModel,
        before: WorkspaceSnapshot,
        pass1: CompileFilesOutcome,
        previousDecls: Map<Path, Set<SemanticIndexer.DeclarationSignature>>,
    ): List<Path> {
        val apiChanged = changed.filterTo(HashSet()) { path ->
            path !in pass1.stillRefused && (
                semanticIndexer.declarationsOf(path.toUri()) != previousDecls[path] ||
                    pass1.snapshot.declaredOf(path) != before.declaredOf(path)
                )
        }
        if (apiChanged.isEmpty()) return emptyList()
        val changedSet = changed.toSet()
        return workspace.sources.filter { source ->
            source !in changedSet &&
                !semanticIndexer.followsBuffer(source.toUri()) &&
                (
                    pass1.snapshot.references.neededBy(source).any(apiChanged::contains) ||
                        before.references.neededBy(source).any(apiChanged::contains)
                    )
        }
    }

    private suspend fun <T> inTurn(compile: suspend () -> T): T = withContext(Dispatchers.IO) {
        turn.withLock { compile() }
    }

    /** Whether [uri]'s document must be rebuilt from disk; drops it when there is no source file to build from. */
    private fun needsRefresh(uri: URI): Boolean {
        // Owned before the open check: a reopen in between makes this removal stale (#1184).
        val ticket = ownership.begin(uri)
        if (semanticIndexer.followsBuffer(uri)) return false
        val path = UriPathConverter.toPath(uri)?.takeIf { it.extension.equals("groovy", ignoreCase = true) }
        // Read once: the file may vanish between a check and the read (a checkout in progress).
        val content = path?.let { runSuspendCatching { it.readText() }.getOrNull() }
        if (content == null) {
            ownership.commit(ticket) { if (!semanticIndexer.followsBuffer(uri)) semanticIndexer.remove(uri) }
        }
        return content != null && !semanticIndexer.isCurrent(uri, content)
    }

    /** Works out which of the workspace's files each one refers to, from what they declare on disk now. */
    private suspend fun references(
        workspace: WorkspaceModel,
        known: WorkspaceSnapshot?,
        forceRead: Set<Path> = emptySet(),
    ): WorkspaceSnapshot {
        val facts = workspaceMap(workspace.sources) { source ->
            val stamp = FileStamp.of(source)
            known?.factsFor(source, stamp)?.takeIf { source !in forceRead }
                ?: runSuspendCatching { source.readText() }.fold(
                    onSuccess = { text ->
                        val hash = contentHash(text)
                        val declared = known?.declaredIn(source, hash) ?: declaredIn(source, text, hash, workspace)
                        SourceFacts(hash, declared, stamp)
                    },
                    onFailure = { error ->
                        logger.warn(error) { "Cannot read $source" }
                        SourceFacts(contentHash = null, declared = null, stamp = null)
                    },
                )
        }
        return WorkspaceSnapshot(workspace.sources.zip(facts).toMap())
    }

    /**
     * The classes [source] declares in [text], or null when it does not parse. The symbol index answers when it was
     * built from this text: until a watcher event is handled it still describes the file as it was before.
     */
    private suspend fun declaredIn(
        source: Path,
        text: String,
        hash: String,
        workspace: WorkspaceModel,
    ): DeclaredClasses? {
        val indexed = symbolIndexer?.classesIn(source.toUri(), hash) ?: return parsedClasses(source, text, workspace)
        return DeclaredClasses.of(indexed.map { it.node })
            // An index without classes also stands for a file that is only a script, or that does not parse.
            ?: parsedClasses(source, text, workspace)
    }

    private suspend fun parsedClasses(source: Path, text: String, workspace: WorkspaceModel): DeclaredClasses? = try {
        val job = currentCoroutineContext()
        val request = ParseRequest(
            uri = source.toUri(),
            content = text,
            classpath = workspace.classpath,
            sourceRoots = workspace.sourceRoots,
            locatorCandidates = compilationLocatorCandidates(source.toUri(), source),
            compilePhase = Phases.CONVERSION,
            checkCancelled = { job.ensureActive() },
        )
        val result = workerSessionManager.parse(request)
        result.compilationUnit.classLoader.use {
            job.ensureActive()
            result.ast?.classes?.let(DeclaredClasses::of)
        }
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        // Worker conversion boundary: skip unreadable or broken files during workspace class scan
        rethrowIfCancellationOrError(e)
        logger.warn(e) { "Cannot read the classes of $source" }
        null
    }

    /**
     * Compiles [sources] in parallel, each in its own unit.
     *
     * That can take minutes, and files may change meanwhile. One that was compiled before a file it needs changed,
     * with a list of classes that did not have that file's new ones, or whose semantic publication was retired by a
     * newer generation, is compiled again: its own text is the same, so no later refresh would repair it. The snapshot
     * returned is the one the last documents were built with, omitting any file whose publication was still retired
     * after [MAX_REPEATS] so the next refresh compiles it.
     */
    private suspend fun compileFiles(
        sources: List<Path>,
        workspace: WorkspaceModel,
        start: WorkspaceSnapshot,
        again: Boolean,
    ): CompileFilesOutcome {
        if (sources.isEmpty()) {
            val empty = WorkspaceCompilationResult(compiled = emptySet(), errors = emptyList(), success = true)
            return CompileFilesOutcome(empty, start, emptySet())
        }
        var snapshot = start
        val results = compileAll(sources, workspace, snapshot.references, again).toMutableMap()
        fun refused(): Set<Path> = results.filterValues { it.retired }.keys
        var now = references(workspace, snapshot)
        var outdated = (now.outdatedSince(snapshot, sources) + refused()).distinct()
        var round = 0
        while (outdated.isNotEmpty() && round < MAX_REPEATS) {
            round++
            logger.debug { "Compiling ${outdated.size} files again: they or files they need changed" }
            results += compileAll(outdated, workspace, now.references, again = true)
            snapshot = now
            now = references(workspace, snapshot)
            outdated = (now.outdatedSince(snapshot, sources) + refused()).distinct()
        }
        val stillRefused = refused()
        if (outdated.isNotEmpty()) {
            logger.warn { "Files keep changing: ${outdated.size} of ${sources.size} compiled are out of date" }
        }
        val errors = results.values.flatMap { it.errors }
        val untyped = results.values.count { it.typesUnresolved }
        if (untyped > 0) logger.info { "$untyped of ${sources.size} files compiled without resolved types" }
        val result = WorkspaceCompilationResult(
            compiled = results.values.filter { it.compiled }.mapTo(LinkedHashSet()) { it.uri },
            errors = errors,
            success = errors.isEmpty(),
        )
        return CompileFilesOutcome(result, snapshot, stillRefused)
    }

    private suspend fun compileAll(
        sources: List<Path>,
        workspace: WorkspaceModel,
        references: WorkspaceReferences,
        again: Boolean,
    ): Map<Path, FileCompilationResult> = workspaceMap(sources) {
        it to compileFile(it, workspace, references, again)
    }.toMap()

    /** Compiles one file with the workspace files it needs; [again] when only those may have changed. */
    private suspend fun compileFile(
        sourcePath: Path,
        workspace: WorkspaceModel,
        references: WorkspaceReferences,
        again: Boolean,
    ): FileCompilationResult {
        val uri = sourcePath.toUri()
        val job = currentCoroutineContext().job
        val publication = semanticIndexer.begin(uri, inputsChanged = again, owner = job)

        return try {
            // Read file content
            val content = sourcePath.readText()

            // Build locator candidates for this file
            val locatorCandidates = compilationLocatorCandidates(uri, sourcePath)

            // A retired workspace job must not start another compiler phase or publish its result.
            job.ensureActive()
            // Create parse request with SEMANTIC_ANALYSIS phase for full type resolution
            val parseRequest = ParseRequest(
                uri = uri,
                content = content,
                classpath = workspace.classpath,
                sourceRoots = workspace.sourceRoots,
                workspaceSources = references.neededBy(sourcePath),
                locatorCandidates = locatorCandidates,
                compilePhase = Phases.SEMANTIC_ANALYSIS,
                // Groovy would still find these by their file names, and fail this file with them.
                excludedSources = references.unreadable - sourcePath,
                checkCancelled = { job.ensureActive() },
            )

            // Parse using worker session
            val parseResult = workerSessionManager.parse(parseRequest)
            // The semantic index consumes the AST synchronously and keeps only detached records.
            parseResult.compilationUnit.classLoader.use {
                job.ensureActive()
                publishResult(publication, content, parseResult)
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Worker compilation boundary: isolate single-file compiler failures within workspace indexing
            rethrowIfCancellationOrError(e) // cancellation is not a compile error of this file
            logger.error(e) { "Exception compiling $uri" }
            semanticAnalysisFailure(uri, e.message ?: "Unknown error: ${e.javaClass.simpleName}")
        } finally {
            publication.close()
        }
    }

    private fun publishResult(
        publication: SemanticIndexer.Publication,
        content: String,
        parseResult: ParseResult,
    ): FileCompilationResult {
        val uri = publication.uri
        if (parseResult.outcome.isDegraded) logger.debug { parseResult.outcome.describe(uri.toString()) }

        // Extract module
        val module = parseResult.ast
        return if (module != null) {
            logger.debug { "Successfully compiled: $uri" }
            semanticIndexer.publish(
                publication,
                content,
                module,
                parseResult.outcome.achievedPhase,
                fromBuffer = false,
            )
            val errors = parseResult.diagnostics.filter { it.severity == ParserSeverity.ERROR }.map {
                CompilationError(uri, it.message, "SEMANTIC_ANALYSIS")
            }
            FileCompilationResult(
                uri,
                compiled = true,
                errors,
                parseResult.outcome.typesUnresolved,
                retired = semanticIndexer.isRetired(publication),
            )
        } else {
            val errorMessage = if (parseResult.diagnostics.isNotEmpty()) {
                parseResult.diagnostics.joinToString("; ") { it.message }
            } else {
                "No AST produced"
            }
            logger.warn { "Failed to compile $uri: $errorMessage" }
            semanticAnalysisFailure(uri, errorMessage)
        }
    }

    private fun semanticAnalysisFailure(uri: URI, message: String) = FileCompilationResult(
        uri,
        compiled = false,
        listOf(CompilationError(uri = uri, message = message, phase = "SEMANTIC_ANALYSIS")),
    )

    /** Outcome of [compileFiles], keeping the complete snapshot and still-refused files distinct across passes. */
    private class CompileFilesOutcome(
        val result: WorkspaceCompilationResult,
        val snapshot: WorkspaceSnapshot,
        val stillRefused: Set<Path>,
    )

    /** One file's outcome: whether it produced an AST, its errors, and whether a newer generation retired it. */
    private class FileCompilationResult(
        val uri: URI,
        val compiled: Boolean,
        val errors: List<CompilationError>,
        val typesUnresolved: Boolean = false,
        val retired: Boolean = false,
    )

    /** File stat stamp used to avoid re-reading and hashing unchanged files across refreshes. */
    private data class FileStamp(val fileKey: Any?, val lastModifiedTime: FileTime, val size: Long) {
        companion object {
            fun of(source: Path): FileStamp? = runCatching {
                val attrs = Files.readAttributes(source, BasicFileAttributes::class.java)
                if (!attrs.isRegularFile) return@runCatching null
                FileStamp(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size())
            }.getOrNull()
        }
    }

    /** What a source held when it was read; [contentHash] is null when it could not be. */
    private class SourceFacts(val contentHash: String?, val declared: DeclaredClasses?, val stamp: FileStamp? = null)

    /** What every workspace file held at one moment, and how they refer to each other. */
    private class WorkspaceSnapshot(private val facts: Map<Path, SourceFacts>) {
        val sources: Set<Path> get() = facts.keys
        val references = WorkspaceReferences(
            facts.keys.toList(),
            facts.mapNotNull { (source, held) -> held.declared?.let { source to it } }.toMap(),
        )

        /** Cached facts for [source] when its stat stamp matches [stamp] and it was previously readable. */
        fun factsFor(source: Path, stamp: FileStamp?): SourceFacts? {
            if (stamp == null) return null
            return facts[source]?.takeIf { it.contentHash != null && it.stamp == stamp }
        }

        /** What [source] declared in this snapshot, or null when unreadable. */
        fun declaredOf(source: Path): DeclaredClasses? = facts[source]?.declared

        /** What [source] declared, if it held the text with [hash]. */
        fun declaredIn(source: Path, hash: String): DeclaredClasses? =
            facts[source]?.takeIf { it.contentHash == hash }?.declared

        /** Copy without [omitted] so the next refresh compiles them even when their text did not change. */
        fun without(omitted: Set<Path>): WorkspaceSnapshot =
            if (omitted.isEmpty()) this else WorkspaceSnapshot(facts - omitted)

        /** Those of [among] that changed since [earlier], or need or needed a file that did, or came or went. */
        fun outdatedSince(earlier: WorkspaceSnapshot, among: List<Path>): List<Path> {
            val changed = (sources + earlier.sources).filterTo(HashSet()) {
                facts[it]?.contentHash != earlier.facts[it]?.contentHash
            }
            if (changed.isEmpty()) return emptyList()
            return among.filter { source ->
                source in changed || references.neededBy(source).any(changed::contains) ||
                    earlier.references.neededBy(source).any(changed::contains)
            }
        }
    }

    private companion object {
        /** How often one call compiles files again. A workspace that never stops changing must not keep it going. */
        const val MAX_REPEATS = 3
    }
}

/**
 * Run at most [parallelism] worker coroutines, not one coroutine per source. Each result occupies its input slot;
 * failure cancels the sibling and no partial list escapes. The caller's cancellation stops admission of more work.
 */
internal suspend fun <T, R : Any> workspaceMap(
    inputs: List<T>,
    parallelism: Int = workspaceParallelism(),
    transform: suspend (T) -> R,
): List<R> = coroutineScope {
    require(parallelism > 0)
    val nextLock = Mutex()
    var next = 0
    val results = MutableList<R?>(inputs.size) { null }
    val workers = List(minOf(parallelism, inputs.size)) {
        async(Dispatchers.Default) {
            while (true) {
                currentCoroutineContext().ensureActive()
                val index = nextLock.withLock { if (next < inputs.size) next++ else null } ?: break
                currentCoroutineContext().ensureActive()
                val result = transform(inputs[index])
                currentCoroutineContext().ensureActive()
                results[index] = result
            }
        }
    }
    workers.awaitAll()
    results.map { checkNotNull(it) }
}

private suspend fun WorkspaceReferences.exceedsStartupBudget(sources: List<Path>, limit: Long): Boolean {
    var total = 0L
    for (source in sources) {
        currentCoroutineContext().ensureActive()
        total += 1L + neededBy(source).size
        if (total > limit) return true
    }
    return false
}

/** Leave one CPU to foreground work on a two-core host, and never occupy more than two workers. */
private fun workspaceParallelism(): Int = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 2)
