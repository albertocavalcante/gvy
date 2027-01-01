// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.symbols.Symbol
import com.github.albertocavalcante.groovyparser.ast.symbols.SymbolIndex
import com.github.albertocavalcante.groovyparser.ast.symbols.buildFromVisitor
import com.github.albertocavalcante.groovyparser.ast.symbols.detachAst
import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.concurrent.Counter
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

internal data class ClassLocation(val path: Path, val contentHash: String)

/**
 * Service for indexing Groovy source files to extract symbols for resolution.
 *
 * Holds one [SymbolIndex] per file, stamped with a hash of the content it was built from. A caller that
 * has the current content ([ensureIndexed], [indexFile]) therefore never gets an index of older content,
 * and every compile - including a compile cache hit - can restore an index that is missing.
 *
 * The map is deliberately unbounded: it is the workspace-wide symbol index, so evicting a file would
 * silently drop it from workspace symbols, completion and navigation. Entries leave through [invalidate],
 * [clear], or when [indexFile] finds the file gone.
 *
 * Every write and removal is committed under [ownership] with a ticket taken before its source was read, so
 * work retired by invalidation (or by the file being reopened or closed) cannot replace or erase newer facts.
 *
 * Thread-safe: backed by a ConcurrentHashMap; writes are serialized with invalidation by [ownership].
 *
 * @param ioDispatcher Coroutine dispatcher for IO-bound operations
 * @param workerSessionManager Manager for parser worker sessions
 * @param workspaceManager Workspace configuration and classpath provider
 * @param ownership Publication fence shared with the compilation cache of the same files
 */
class SymbolIndexingService(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val workerSessionManager: WorkerSessionManager,
    private val workspaceManager: WorkspaceManager,
    private val ownership: ArtifactOwnership = ArtifactOwnership(),
    /** Listed copies an open buffer under another spelling stands for (#1446): left out of [getAllSymbolIndices]. */
    private val shadowed: () -> Set<URI> = { emptySet() },
    /** Whether [uri] is open in the editor: its buffer, indexed by the compile path, wins over the disk. */
    private val isOpen: (URI) -> Boolean = { false },
) {
    private var interactiveFacts: InteractiveSourceFacts? = null

    /** The compiler and its disk index share both the publication fence and the declaration cache. */
    internal constructor(
        ioDispatcher: CoroutineDispatcher,
        workerSessionManager: WorkerSessionManager,
        workspaceManager: WorkspaceManager,
        cache: CompilationCacheService,
        shadowed: () -> Set<URI>,
        isOpen: (URI) -> Boolean,
    ) : this(ioDispatcher, workerSessionManager, workspaceManager, cache.ownership, shadowed, isOpen) {
        interactiveFacts = cache.interactiveFacts
    }

    companion object {
        /**
         * Batch size for parallel workspace indexing.
         * Balances parallelism with resource usage.
         */
        private const val INDEXING_BATCH_SIZE = 10
    }

    /** An index together with the hash of the content it was built from, built before it is committed. */
    internal class Prepared(val contentHash: String, val index: SymbolIndex) {
        /** Classes this file declares; feeds the class-name lookup (#861). */
        val classes: List<Symbol.Class> = index.getUris().flatMap(index::getSymbols).filterIsInstance<Symbol.Class>()

        /** Detached class FQNs (top-level and named nested) and paths; built before the ownership fence. */
        val declaredPaths: Map<String, List<Path>> = classes
            .filterNot { symbol ->
                symbol.node.outerClass != null &&
                    symbol.name.split('$').drop(1).any { it.firstOrNull()?.isDigit() == true }
            }
            .mapNotNull { symbol ->
                runCatching { Path.of(symbol.uri) }.getOrNull()?.let { symbol.fullyQualifiedName to it }
            }.groupBy({ it.first }, { it.second })
    }

    private val logger = KotlinLogging.logger {}

    // Every change to [entries] goes through [classNames] so the two stay consistent; [clear] swaps it under the same
    // lock that every write holds, so a write never lands in the map a clear just replaced (#1342).
    private val publishedEntries = SwappableConcurrentMap { ConcurrentHashMap<URI, Prepared>() }
    private val entries: ConcurrentHashMap<URI, Prepared> get() = publishedEntries.map
    private val classNames = WorkspaceClassNames()
    private val sortedIndices = SortedIndicesCache()

    /** Recorded class-name keys, for tests that prove removals leave nothing behind. */
    internal val classNameKeys: Set<String> get() = classNames.keys()

    /** Gets the stored symbol index for a file, or null if none has been built. */
    fun getSymbolIndex(uri: URI): SymbolIndex? = entries[uri]?.index

    /** The classes [uri] declares when its stored index was built from the text with [contentHash], or null. */
    internal fun classesIn(uri: URI, contentHash: String): List<Symbol.Class>? =
        entries[uri]?.takeIf { it.contentHash == contentHash }?.classes

    /** Builds the index of [astModel], compiled from [content], without storing it: see [install]. */
    internal fun prepare(content: String, astModel: GroovyAstModel): Prepared = build(contentHash(content), astModel)

    /** Stores [prepared] for [uri]. Only call inside an [ArtifactOwnership.commit] of a current ticket. */
    internal fun install(uri: URI, prepared: Prepared) {
        unparseable.remove(uri)
        classNames.replace(uri, prepared.classes) {
            entries.put(uri, prepared).also { sortedIndices.invalidate() }?.classes
        }
    }

    /** Whether the stored index of [uri] was built from exactly [snapshot]'s text; older text is not current. */
    fun isIndexed(uri: URI, snapshot: DocumentSnapshot): Boolean = entries[uri]?.contentHash == snapshot.contentHash

    /** Text known not to parse, so readiness checks skip it (#1344); removed with this file's index. */
    internal val unparseable = UnparseableTexts(ownership)

    /**
     * Returns the index for [content], building it from [astModelProvider] only when the stored one was built
     * from different content (or is missing). Cheap on the compile-cache-hit path. Stores nothing, and returns
     * null, once [ticket] was retired.
     */
    internal fun ensureIndexed(
        ticket: ArtifactOwnership.Ticket,
        content: String,
        astModelProvider: () -> GroovyAstModel?,
    ): SymbolIndex? {
        val hash = contentHash(content)
        entries[ticket.uri]?.takeIf { it.contentHash == hash }?.let { stored ->
            // A matching index answers only a current ticket, so a non-null result always means "committed or
            // already current for this ticket" (#1399)
            return stored.index.takeIf { ownership.isCurrent(ticket) }
        }
        val astModel = astModelProvider() ?: return null
        val prepared = build(hash, astModel)
        return prepared.index.takeIf { ownership.commit(ticket) { install(ticket.uri, prepared) } }
    }

    /**
     * Gets all symbol indices, in deterministic order (sorted by URI).
     *
     * @return Map of URI to SymbolIndex for all indexed files
     */
    fun getAllSymbolIndices(): Map<URI, SymbolIndex> = sortedIndices.getOrBuild(entries, shadowed())

    /**
     * Every class of every indexed workspace file, in file (URI) order, from each file's cached class list.
     * Skips the files [shadowed] hides, exactly as [getAllSymbolIndices] does, and reads lazily, so a caller
     * that stops early never touches the remaining files. A property, because the class already has many functions.
     */
    internal val indexedClasses: Sequence<Symbol.Class>
        get() {
            val hidden = shadowed()
            return entries.entries.asSequence()
                .filter { it.key !in hidden }
                .sortedBy { it.key }
                .flatMap { it.value.classes.asSequence() }
        }

    /**
     * Workspace classes matching [query], ordered by file. Reads only the files that declare a matching
     * name instead of scanning every file's symbols (#861); each result is checked against the file's
     * current entry, so a racing replacement never surfaces a class the file no longer declares.
     */
    fun findClasses(query: ClassNameQuery): List<Symbol.Class> =
        classNames.files(query).sorted().flatMap { entries[it]?.classes.orEmpty() }.filter(query::matches)

    internal val classLocator = ClassLocator()

    /** The exact locator answer and the indexed content that produced it, without file access. */
    internal inner class ClassLocator {
        fun find(name: String, self: Path?): List<ClassLocation> =
            classNames.files(ClassNameQuery.Exact(name.substringAfterLast('.'))).sorted().flatMap { uri ->
                val prepared = entries[uri] ?: return@flatMap emptyList()
                prepared.declaredPaths[name].orEmpty().filter { it != self }
                    .map { ClassLocation(it, prepared.contentHash) }
            }.distinctBy { it.path }
    }

    /**
     * Indexes a single workspace file for symbol resolution.
     * Lightweight operation that parses and builds SymbolIndex without full compilation.
     * Re-indexes when the file's content changed since it was last indexed, and drops the entry
     * when the file no longer exists.
     *
     * @param uri The URI of the file to index
     * @return SymbolIndex if indexing succeeded, null otherwise
     */
    suspend fun indexFile(uri: URI): SymbolIndex? = indexFile(uri, ownership.begin(uri))

    private suspend fun indexFile(uri: URI, ticket: ArtifactOwnership.Ticket): SymbolIndex? {
        // An open file is indexed from its buffer when it compiles; a save or watcher event must not
        // replace that with the disk copy the user is not looking at.
        if (isOpen(uri)) return entries[uri]?.index
        val path = UriPathConverter.toPath(uri) ?: return null

        if (!Files.isRegularFile(path)) {
            logger.debug { "File does not exist or is not a regular file: $uri" }
            commitFromDisk(ticket) {
                classNames.replace(uri, emptyList()) {
                    entries.remove(uri).also { sortedIndices.invalidate() }?.classes
                }
            }
            return null
        }

        return performIndexing(uri, path, ticket)
    }

    /**
     * Indexes all workspace source files in the background, in parallel batches.
     *
     * [onProgress] receives (files done, total) once after each batch, from the calling coroutine: calls never
     * overlap, each happens after the previous one, and the counts only grow, ending at the total. A caller may
     * therefore keep plain state between calls and send each count straight to the client.
     *
     * @param uris List of URIs to index
     * @param onProgress Callback invoked with (indexed, total) progress
     */
    suspend fun indexAllWorkspaceSources(uris: List<URI>, onProgress: (Int, Int) -> Unit = { _, _ -> }) {
        if (uris.isEmpty()) {
            logger.debug { "No workspace sources to index" }
            return
        }

        logger.info { "Starting workspace indexing: ${uris.size} files" }
        val total = uris.size
        var indexed = 0

        // Index files in parallel batches
        // NOTE: Batch size balances parallelism with resource usage
        // Uses ioDispatcher since call chain includes blocking I/O (Files.readString)
        uris.chunked(INDEXING_BATCH_SIZE).forEach { batch ->
            coroutineScope {
                batch.forEach { uri ->
                    @Suppress("kotlin:S6311") // NOSONAR - IO dispatcher required for blocking file operations
                    launch(ioDispatcher) {
                        indexFileContained(uri)
                    }
                }
            }
            // Reported here, after the batch joined, rather than from its workers: a count taken by one worker
            // could otherwise reach the client after a larger count taken by another.
            indexed += batch.size
            onProgress(indexed, total)
        }

        logger.info { "Workspace indexing complete: $indexed/$total files indexed" }
    }

    /**
     * Invalidates the stored symbol index for a specific URI.
     *
     * @param uri The URI to invalidate
     */
    fun invalidate(uri: URI) {
        unparseable.remove(uri)
        classNames.replace(uri, emptyList()) {
            entries.remove(uri).also { sortedIndices.invalidate() }?.classes
        }
    }

    /**
     * After [uri] is closed its disk copy is what the workspace holds again: re-index from disk (a no-op
     * when the buffer matched it), or drop the entry of a buffer that has no file (`untitled:`).
     *
     * [ticket] is taken when the buffer closed: once the document is reopened it is stale, so a delayed
     * refresh cannot erase or replace the facts of the new buffer.
     */
    suspend fun refreshAfterClose(uri: URI, ticket: ArtifactOwnership.Ticket = ownership.begin(uri)) {
        unparseable.remove(uri) // the closed buffer's text is gone; a reopen starts over
        if (UriPathConverter.toPath(uri) == null) {
            commitFromDisk(ticket) {
                classNames.replace(uri, emptyList()) {
                    entries.remove(uri).also { sortedIndices.invalidate() }?.classes
                }
            }
        } else {
            indexFile(uri, ticket)
        }
    }

    /**
     * Clears all symbol indices.
     * Used when workspace configuration changes significantly.
     */
    fun clear() {
        unparseable.clear()
        classNames.clear {
            publishedEntries.swapEmpty()
            sortedIndices.invalidate()
        }
    }

    // Private helper methods

    /**
     * Applies a disk-derived [write] while [ticket] is current and no buffer is open, checked under the same
     * fence that a reopen advances through: it never replaces or removes an open buffer's facts.
     */
    private fun commitFromDisk(ticket: ArtifactOwnership.Ticket, write: () -> Unit): Boolean {
        var applied = false
        ownership.commit(ticket) {
            if (!isOpen(ticket.uri)) {
                write()
                applied = true
            }
        }
        return applied
    }

    /**
     * Performs the actual indexing of a file.
     * Catches all exceptions to prevent individual file failures from stopping batch indexing.
     */
    @Suppress("TooGenericExceptionCaught") // NOTE: Various exceptions possible (IOException, ParseException, etc.)
    private suspend fun performIndexing(uri: URI, path: Path, ticket: ArtifactOwnership.Ticket): SymbolIndex? = try {
        val content = Files.readString(path)
        val hash = contentHash(content)
        entries[uri]?.takeIf { it.contentHash == hash }?.let {
            logger.debug { "File already indexed: $uri" }
            return it.index
        }

        // Parse the source code for indexing
        // Note: GroovyParserFacade automatically retries at CONVERSION phase if it detects
        // Script fallback (when a class extends groovy.lang.Script due to unresolved superclass)
        val workspace = workspaceManager.current()
        val worker = interactiveFacts?.captureWorker(workerSessionManager) ?: workerSessionManager.current()
        val parseResult = worker.parse(
            ParseRequest(
                uri = uri,
                content = content,
                classpath = workspace.classpath,
                sourceRoots = workspace.sourceRoots,
                workspaceSources = emptyList(), // Don't recurse during indexing
                locatorCandidates = compilationLocatorCandidates(uri, path),
            ),
        )

        // Opened (or retired) while it was parsed: the newer facts win over this disk copy.
        // Close the transient compiler classloader immediately after extracting detached symbols/facts
        // so workspace indexing does not leak URLClassLoader handles (#3275).
        val prepared = parseResult.compilationUnit.classLoader.use {
            val built = build(hash, parseResult.astModel)
            built.index.detachAst()
            val installed = commitFromDisk(ticket) { install(uri, built) }
            if (installed && workspace.sources.size <= MAX_INTERACTIVE_SOURCES) {
                interactiveFacts?.seed(path, hash, worker, parseResult, content)
            }
            if (installed) built else null
        }
        if (prepared != null) {
            logger.debug { "Indexed workspace file: $uri" }
            prepared.index
        } else {
            entries[uri]?.index
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn(e) { "Failed to index workspace file: $uri" }
        null
    }

    /** Indexes one file of a batch; a failure is logged so it cannot stop the rest of the batch. */
    @Suppress("TooGenericExceptionCaught") // NOTE: Various exceptions possible (IOException, ParseException, etc.)
    private suspend fun indexFileContained(uri: URI) {
        try {
            indexFile(uri)
        } catch (e: CancellationException) {
            throw e // Re-throw cancellation
        } catch (e: Exception) {
            // Catch all to prevent batch failure from stopping entire indexing
            logger.warn(e) { "Failed to index file: $uri" }
        }
    }
}

private fun build(contentHash: String, astModel: GroovyAstModel) =
    SymbolIndexingService.Prepared(contentHash, SymbolIndex().buildFromVisitor(astModel))

/** Caches the sorted [SymbolIndexingService.getAllSymbolIndices] map across unchanged generations and shadow sets. */
private class SortedIndicesCache {
    private class Snapshot(val generation: Long, val hidden: Set<URI>, val indices: Map<URI, SymbolIndex>)

    private val generation = Counter()
    private val cached = SharedValue<Snapshot?>(null)

    fun invalidate() {
        generation.increment()
        cached.set(null)
    }

    fun getOrBuild(entries: Map<URI, SymbolIndexingService.Prepared>, hidden: Set<URI>): Map<URI, SymbolIndex> {
        val gen = generation.value
        cached.value?.takeIf { it.generation == gen && it.hidden == hidden }?.let { return it.indices }
        val sorted = Collections.unmodifiableMap(
            entries.entries.filter { it.key !in hidden }.sortedBy { it.key }
                .associateTo(LinkedHashMap()) { it.key to it.value.index },
        )
        if (generation.value == gen) {
            val hiddenKey = if (hidden.isEmpty()) emptySet() else HashSet(hidden)
            cached.set(Snapshot(gen, hiddenKey, sorted))
        }
        return sorted
    }
}
