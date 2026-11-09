package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.Deferred
import java.net.URI

/**
 * Service for managing compilation result caching and async compilation job tracking.
 *
 * This service wraps the CompilationCache and provides additional functionality
 * for tracking ongoing compilation jobs to enable async coordination and job reuse.
 *
 * Thread-safe: the bounded CompilationCache is internally synchronized and job tracking uses ConcurrentHashMap.
 * Cached results are LRU-bounded (open documents are never evicted); see [CompilationCache].
 */
class CompilationCacheService(
    maxEntries: Int = CompilationCache.DEFAULT_MAX_ENTRIES,
    isOpen: (URI) -> Boolean = { false },
    internal val publicationGuard: ArtifactPublicationGuard = ArtifactPublicationGuard(),
) {
    private val cache = CompilationCache(maxEntries, isOpen)
    private val compilationJobs = mutableMapOf<URI, PendingCompilation>()

    /**
     * Gets cached ParseResult if content AND configuration fingerprint match.
     * Returns null if not cached, content has changed, or configuration has changed.
     * Issue #743: Cache coherency through configuration fingerprinting.
     *
     * @param uri The URI of the file
     * @param content The current content of the file
     * @param configFingerprint The current workspace configuration fingerprint
     * @return ParseResult if cached and both content and fingerprint match, null otherwise
     */
    fun getCached(uri: URI, content: String, configFingerprint: String): ParseResult? =
        cache.get(uri, content, configFingerprint)

    internal fun getCachedSnapshot(uri: URI, content: String, fingerprint: String): CachedCompilation? =
        cache.getSnapshot(uri, content, fingerprint)

    /**
     * Gets cached ParseResult if content matches (ignores configuration fingerprint).
     * For backward compatibility with callers that don't have fingerprint context.
     *
     * @param uri The URI of the file
     * @param content The current content of the file
     * @return ParseResult if cached and content matches, null otherwise
     */
    fun getCached(uri: URI, content: String): ParseResult? = cache.get(uri, content)

    /**
     * Gets cached ParseResult without content validation.
     * Returns null if not cached.
     *
     * @param uri The URI of the file
     * @return ParseResult if cached, null otherwise
     */
    fun getCached(uri: URI): ParseResult? = cache.get(uri)

    /**
     * Gets cached content and ParseResult pair.
     * Returns null if not cached.
     *
     * @param uri The URI of the file
     * @return Pair of (content, ParseResult) if cached, null otherwise
     */
    fun getCachedWithContent(uri: URI): Pair<String, ParseResult>? = cache.getWithContent(uri)

    /**
     * Stores a ParseResult in the cache with configuration fingerprint.
     * Issue #743: Cache coherency through configuration fingerprinting.
     *
     * @param uri The URI of the file
     * @param content The content that was compiled
     * @param parseResult The result of compilation
     * @param configFingerprint The workspace configuration fingerprint at compilation time
     */
    fun putCached(uri: URI, content: String, parseResult: ParseResult, configFingerprint: String) {
        cache.put(uri, content, parseResult, configFingerprint)
    }

    /**
     * Stores a ParseResult in the cache (backward compatibility, no fingerprint).
     *
     * @param uri The URI of the file
     * @param content The content that was compiled
     * @param parseResult The result of compilation
     */
    fun putCached(uri: URI, content: String, parseResult: ParseResult) {
        cache.put(uri, content, parseResult)
    }

    /** Pure cache removal for an already-authorized disk publication. */
    internal fun evictCached(uri: URI) = cache.invalidate(uri)

    internal fun getPublication(uri: URI): CompilationPublication? = cache.getPublication(uri)

    internal fun getPublishedCompilation(uri: URI): CompilationPublication? = cache.getPublishedCompilation(uri)

    internal fun putPublished(
        uri: URI,
        content: String,
        parsed: ParseResult,
        publication: CompilationPublication,
        fullyPublished: Boolean = false,
    ) = cache.putPublished(uri, content, parsed, publication, fullyPublished)

    /**
     * Atomically selects compatible work or registers a new lazy job before it can start.
     * [create] must only construct work; starting it and external lifecycle callbacks belong outside
     * the map operation. Late handler attachment also cleans up an already finished/cancelled job.
     */
    internal fun registerCompilation(
        uri: URI,
        identity: CompilationIdentity,
        create: () -> Deferred<CompilationResult>,
    ): Deferred<CompilationResult> {
        publicationGuard.transaction {
            compilationJobs[uri]?.takeIf { it.isPending && it.identity.matches(identity) }?.deferred
        }?.let { return it }
        val candidate = PendingCompilation(identity, create())
        val selected = selectCompilation(uri, candidate)
        attachCleanup(uri, selected)
        if (selected !== candidate) candidate.deferred.cancel()
        return selected.deferred
    }

    /** Candidate construction and completion callbacks must happen outside the publication gate. */
    internal fun selectCompilation(
        uri: URI,
        candidate: PendingCompilation,
        activate: () -> Boolean = { true },
    ): PendingCompilation = publicationGuard.transaction {
        val existing = compilationJobs[uri]
        if (existing != null && existing.isPending && existing.identity.matches(candidate.identity)) {
            existing
        } else {
            if (candidate.isPending && activate()) compilationJobs[uri] = candidate
            candidate
        }
    }

    internal fun attachCleanup(uri: URI, compilation: PendingCompilation) {
        compilation.deferred.invokeOnCompletion {
            publicationGuard.transaction {
                if (compilationJobs[uri] === compilation) compilationJobs.remove(uri)
            }
        }
    }

    /**
     * Gets an active compilation job if one exists.
     * Returns null if no compilation is in progress for the URI.
     *
     * @param uri The URI to check
     * @return Deferred compilation job if active, null otherwise
     */
    fun getActiveCompilation(uri: URI): Deferred<CompilationResult>? =
        publicationGuard.transaction { compilationJobs[uri]?.deferred }

    /**
     * Unmanaged callers have no authoritative buffer text. They may await the latest unversioned
     * request with the current configuration, but never adopt an old open-document job after close.
     */
    internal fun getPendingCompilation(uri: URI, configurationFingerprint: String): PendingCompilation? =
        publicationGuard.transaction { compilationJobs[uri]?.takeIf {
            it.isPending && it.identity.document == null &&
                it.identity.configurationFingerprint == configurationFingerprint &&
                (it.authority == null || publicationGuard.ownsStoredFacts(it.authority.lease))
        } }

    /**
     * Invalidates all cached data for a specific URI.
     * Removes both cached parse results and ongoing compilation jobs.
     *
     * @param uri The URI to invalidate
     */
    fun invalidate(uri: URI) {
        publicationGuard.invalidate(uri) {
            cache.invalidate(uri)
            compilationJobs.remove(uri)
        }
    }

    /**
     * Clears all cached data and compilation jobs.
     * Used when workspace configuration changes significantly.
     */
    fun clear() {
        publicationGuard.clear {
            cache.clear()
            compilationJobs.clear()
        }
    }

    /**
     * Gets cache statistics for monitoring and debugging.
     *
     * @return Map containing cache metrics
     */
    fun getStatistics(): Map<String, Any> = buildMap {
        putAll(cache.getStatistics())
        put("activeCompilations", publicationGuard.transaction { compilationJobs.size })
    }

    /**
     * Gets all currently cached URIs.
     *
     * @return Set of URIs that have cached results
     */
    fun getCachedUris(): Set<URI> = cache.keys()

    /** Changes the maximum number of cached results (open documents are exempt from eviction). */
    fun resize(maxEntries: Int) = cache.resize(maxEntries)
}
