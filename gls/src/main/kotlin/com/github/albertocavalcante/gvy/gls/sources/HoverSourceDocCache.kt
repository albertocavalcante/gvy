// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/**
 * Classification of a binary symbol whose source-JAR Javadoc is cached by [HoverSourceDocCache].
 */
enum class SourceDocMemberKind {
    TYPE,
    METHOD,
    CONSTRUCTOR,
    FIELD,
    ANNOTATION_MEMBER,
}

/**
 * Generation- and artifact-scoped cache key for source-JAR documentation lookups.
 */
data class SourceDocCacheKey(
    val generation: Long,
    val className: String,
    val kind: SourceDocMemberKind,
    val memberName: String? = null,
    val arity: Int? = null,
    val paramSignature: String? = null,
    val artifactUri: String = "",
)

/**
 * Result of executing a source-JAR documentation fetcher.
 *
 * Distinguishes a located source file (whose null/empty documentation can be negatively cached)
 * from a transient resolution failure (e.g. offline/BinaryOnly) that must not poison the cache.
 */
sealed interface SourceDocFetchResult {
    /** Source file was located; [doc] may be null/empty when the symbol is undocumented. */
    data class Cacheable(val doc: Documentation?) : SourceDocFetchResult

    /** Source could not be resolved right now (e.g. `BinaryOnly`); caller gets `Hit(null)` without caching. */
    data object TransientFailure : SourceDocFetchResult
}

/**
 * Outcome of a bounded source-JAR documentation lookup.
 */
sealed interface DocLookupOutcome {
    /** Lookup completed (either from cache or within the latency budget); [doc] is null if undocumented. */
    data class Hit(val doc: Documentation?) : DocLookupOutcome

    /** Lookup exceeded the latency budget; a coalesced background warm is populating the cache. */
    data object Loading : DocLookupOutcome
}

/**
 * Bounded, generation-invalidated LRU cache for source-JAR Javadoc lookups on the LSP hover path.
 *
 * - Cache hits return immediately without I/O.
 * - Cache misses execute [fetcher] on [ioDispatcher] with a bounded [timeoutMs] (default 150ms).
 * - If the lookup exceeds [timeoutMs], at most one coalesced background warm continues on a managed
 *   supervisor scope so subsequent hover requests get an instant hit, while the current request
 *   returns [DocLookupOutcome.Loading] immediately.
 * - Completed empty/null lookups are negatively cached to avoid repeated disk misses.
 */
class HoverSourceDocCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val backgroundTimeoutMs: Long = DEFAULT_BACKGROUND_TIMEOUT_MS,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    parentJob: Job? = null,
) : AutoCloseable {

    init {
        require(maxEntries > 0) { "maxEntries must be positive, got $maxEntries" }
        require(timeoutMs > 0) { "timeoutMs must be positive, got $timeoutMs" }
        require(backgroundTimeoutMs > 0) { "backgroundTimeoutMs must be positive, got $backgroundTimeoutMs" }
    }

    private val logger = KotlinLogging.logger {}
    private val lock = Any()
    private val warmScope = CoroutineScope(SupervisorJob(parentJob) + ioDispatcher)
    private var currentGeneration: Long = 0L
    private var closed: Boolean = false

    private val cache = object : LinkedHashMap<SourceDocCacheKey, CachedDoc>(
        INITIAL_CAPACITY,
        LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SourceDocCacheKey, CachedDoc>): Boolean =
            size > maxEntries
    }

    private val inFlight = mutableMapOf<SourceDocCacheKey, InFlightEntry>()
    private var activeWorkers: Int = 0

    /** Returns the current cache generation used when constructing [SourceDocCacheKey] instances. */
    fun generation(): Long = synchronized(lock) { currentGeneration }

    /** Returns the current number of cached entries (primarily for diagnostics and tests). */
    fun size(): Int = synchronized(lock) { cache.size }

    /** Invalidates all cached entries and bumps the generation so stale in-flight fetches cannot commit. */
    fun invalidateAll() {
        val staleEntries = synchronized(lock) {
            currentGeneration++
            cache.clear()
            inFlight.values.toList().also { inFlight.clear() }
        }
        staleEntries.forEach { it.deferred.cancel() }
    }

    /**
     * Resolves documentation for [key] from cache or executes [fetcher] within [timeoutMs].
     */
    suspend fun lookup(key: SourceDocCacheKey, fetcher: suspend () -> Documentation?): DocLookupOutcome =
        lookupResult(key) { SourceDocFetchResult.Cacheable(fetcher()) }

    /**
     * Resolves documentation for [key] from cache or executes [fetcher] within [timeoutMs],
     * caching only [SourceDocFetchResult.Cacheable] outcomes and never negative-caching
     * [SourceDocFetchResult.TransientFailure].
     */
    suspend fun lookupResult(key: SourceDocCacheKey, fetcher: suspend () -> SourceDocFetchResult): DocLookupOutcome {
        val deferred = when (val decision = acquireOrHit(key, fetcher)) {
            is LookupDecision.Immediate -> return decision.outcome
            is LookupDecision.Await -> decision.deferred
        }
        deferred.start()
        return try {
            withTimeoutOrNull(timeoutMs) {
                val doc = deferred.await()
                val stillValid = synchronized(lock) { !closed && key.generation == currentGeneration }
                DocLookupOutcome.Hit(if (stillValid) doc else null)
            } ?: DocLookupOutcome.Loading
        } catch (cancelled: CancellationException) {
            // Propagate genuine caller cancellation; swallow cache-driven invalidation/close cancellations.
            currentCoroutineContext().ensureActive()
            logger.debug(cancelled) { "Shared source doc fetch was invalidated during lookup for $key" }
            DocLookupOutcome.Hit(null)
        }
    }

    override fun close() {
        val active = synchronized(lock) {
            closed = true
            cache.clear()
            inFlight.values.toList().also { inFlight.clear() }
        }
        active.forEach { it.deferred.cancel() }
        warmScope.cancel()
    }

    @Suppress("ReturnCount")
    private fun acquireOrHit(key: SourceDocCacheKey, fetcher: suspend () -> SourceDocFetchResult): LookupDecision =
        synchronized(lock) {
            if (closed || !warmScope.isActive || key.generation != currentGeneration) {
                return LookupDecision.Immediate(DocLookupOutcome.Hit(null))
            }
            cache[key]?.let { return LookupDecision.Immediate(DocLookupOutcome.Hit(it.doc)) }

            inFlight[key]?.takeUnless { it.deferred.isCancelled }?.let {
                return LookupDecision.Await(it.deferred)
            }
            if (activeWorkers >= MAX_IN_FLIGHT) {
                return LookupDecision.Immediate(DocLookupOutcome.Loading)
            }

            val token = Any()
            activeWorkers++
            val deferred = warmScope.async(start = CoroutineStart.LAZY) {
                executeFetch(key, fetcher)
            }
            // Insert before registering invokeOnCompletion so immediate completion/cancellation cannot leak entries.
            inFlight[key] = InFlightEntry(token, deferred)
            deferred.invokeOnCompletion {
                synchronized(lock) {
                    activeWorkers = (activeWorkers - 1).coerceAtLeast(0)
                    if (inFlight[key]?.token === token) {
                        inFlight.remove(key)
                    }
                }
            }
            LookupDecision.Await(deferred)
        }

    private suspend fun executeFetch(
        key: SourceDocCacheKey,
        fetcher: suspend () -> SourceDocFetchResult,
    ): Documentation? = try {
        val fetchResult = withTimeoutOrNull(backgroundTimeoutMs) { fetcher() }
        when (fetchResult) {
            is SourceDocFetchResult.Cacheable -> {
                val normalizedDoc = fetchResult.doc?.takeUnless { it.isEmpty() }
                storeResult(key, CachedDoc(normalizedDoc))
                normalizedDoc
            }
            SourceDocFetchResult.TransientFailure, null -> null
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        // Best-effort source-JAR documentation fetch; never crash hover or negative-cache transient failures
        rethrowIfCancellationOrError(e)
        logger.debug(e) { "Source doc lookup failed for $key" }
        null
    }

    private fun storeResult(key: SourceDocCacheKey, value: CachedDoc) {
        synchronized(lock) {
            if (!closed && key.generation == currentGeneration) {
                cache[key] = value
            }
        }
    }

    private data class CachedDoc(val doc: Documentation?)

    private class InFlightEntry(val token: Any, val deferred: Deferred<Documentation?>)

    private sealed interface LookupDecision {
        data class Immediate(val outcome: DocLookupOutcome) : LookupDecision
        data class Await(val deferred: Deferred<Documentation?>) : LookupDecision
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 2048
        const val DEFAULT_TIMEOUT_MS = 150L
        const val DEFAULT_BACKGROUND_TIMEOUT_MS = 10_000L
        const val LOADING_NOTICE = "Loading documentation\u2026 (hover again)"

        private const val MAX_IN_FLIGHT = 64
        private const val INITIAL_CAPACITY = 64
        private const val LOAD_FACTOR = 0.75f

        /**
         * Dispatches a typed source-JAR lookup to [navigator] for the symbol described by [key].
         */
        suspend fun fetchFromNavigator(
            navigator: SourceNavigator,
            classpathUri: URI,
            key: SourceDocCacheKey,
            parameterTypes: List<String>? = null,
        ): Documentation? = when (val res = fetchResultFromNavigator(navigator, classpathUri, key, parameterTypes)) {
            is SourceDocFetchResult.Cacheable -> res.doc
            SourceDocFetchResult.TransientFailure -> null
        }

        /**
         * Dispatches a typed source-JAR lookup to [navigator], preserving the distinction between a located
         * source file (`Cacheable`) and a `BinaryOnly` resolution failure (`TransientFailure`).
         */
        suspend fun fetchResultFromNavigator(
            navigator: SourceNavigator,
            classpathUri: URI,
            key: SourceDocCacheKey,
            parameterTypes: List<String>? = null,
        ): SourceDocFetchResult {
            val result = when (key.kind) {
                SourceDocMemberKind.TYPE -> navigator.navigateToSource(classpathUri, key.className)
                SourceDocMemberKind.METHOD -> {
                    val memberName = key.memberName ?: return SourceDocFetchResult.Cacheable(null)
                    if (key.arity == null && parameterTypes == null) {
                        navigator.navigateToMethodSource(classpathUri, key.className, memberName)
                    } else {
                        navigator.navigateToMethodSource(
                            classpathUri,
                            key.className,
                            memberName,
                            key.arity,
                            parameterTypes,
                        )
                    }
                }
                SourceDocMemberKind.CONSTRUCTOR -> navigator.navigateToConstructorSource(
                    classpathUri,
                    key.className,
                    key.arity,
                    parameterTypes,
                )
                SourceDocMemberKind.FIELD -> {
                    val fieldName = key.memberName ?: return SourceDocFetchResult.Cacheable(null)
                    navigator.navigateToFieldSource(classpathUri, key.className, fieldName)
                }
                SourceDocMemberKind.ANNOTATION_MEMBER -> {
                    val memberName = key.memberName ?: return SourceDocFetchResult.Cacheable(null)
                    navigator.navigateToAnnotationMemberSource(classpathUri, key.className, memberName)
                }
            }
            return when (result) {
                is SourceNavigator.SourceResult.SourceLocation ->
                    SourceDocFetchResult.Cacheable(result.documentation?.takeUnless { it.isEmpty() })
                is SourceNavigator.SourceResult.BinaryOnly -> SourceDocFetchResult.TransientFailure
            }
        }
    }
}
