// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseResult
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI

/**
 * Cache entry storing content, parse result, and configuration fingerprint.
 * The fingerprint ensures cache coherency when workspace configuration changes (Issue #743).
 */
internal data class CachedParse(
    val content: String,
    val parseResult: ParseResult,
    val configFingerprint: String,
    val mode: ParseMode?,
    val owned: OwnedSnapshot? = null,
    val fallback: CapturedCompilation? = null,
    val locatorProof: ClassLookupProof? = null,
    val canonicalScriptProof: CanonicalScriptProof? = null,
    val canonicalScriptOutline: CanonicalScriptOutline? = null,
)

/** Context-owned and legacy parses share a single LRU budget, but only legacy publication writes global indexes. */
private data class CacheKey(val uri: URI, val owned: Boolean = false)

/**
 * In-memory cache of compilation results, bounded by an LRU policy.
 *
 * Every cached [ParseResult] holds a whole AST, so an unbounded map grows with every file ever
 * compiled (including files compiled from disk for navigation). Once [maxEntries] is exceeded the
 * least recently used entries are evicted, except documents for which [isOpen] returns true: those
 * are needed by every request and are never evicted. [isOpen] is consulted at eviction time, so the
 * cache needs no didOpen/didClose lifecycle hooks and cannot leak a pin. An evicted file is simply
 * recompiled on next use.
 *
 * The cap is a soft limit when more than [maxEntries] documents are open: only closed entries are
 * ever evicted.
 *
 * Thread-safe: all access goes through a single monitor. Operations are O(1) except an over-cap
 * [put], which scans from the LRU end past open entries to find victims.
 */
class CompilationCache(maxEntries: Int = DEFAULT_MAX_ENTRIES, private val isOpen: (URI) -> Boolean = { false }) {
    private val cap = SharedValue(maxEntries.coerceAtLeast(1))

    /** The cap on cached entries; changed by [resize] under the cache lock and read without it. */
    val maxEntries: Int
        get() = cap.value

    // access-ordered: iteration runs from least to most recently used
    // Every access holds [lock] (not the map itself, which [clear] replaces), so a swap is never observed midway
    private val lock = Any()
    private var entries = newCacheEntries()
    private var hits = 0L
    private var misses = 0L
    private var evictions = 0L

    /**
     * Gets cached result if content AND configuration fingerprint match.
     * Returns null if not cached or if either content or fingerprint has changed.
     */
    fun get(uri: URI, content: String, configFingerprint: String): ParseResult? {
        val key = CacheKey(uri)
        val entry = synchronized(lock) {
            entries[key] ?: run {
                misses++
                return null
            }
        }
        if (entry.content != content || entry.configFingerprint != configFingerprint ||
            entry.locatorProof?.isCurrent() == false
        ) {
            synchronized(lock) { misses++ }
            return null
        }
        return synchronized(lock) {
            val result = entries[key]?.takeIf { it === entry }?.parseResult
            if (result != null) hits++ else misses++
            result
        }
    }

    internal fun getForCompile(
        uri: URI,
        content: String,
        requester: CompilationRequestContext,
        phase: Int,
        mode: ParseMode,
    ): ParseResult? {
        val key = CacheKey(uri)
        val entry = synchronized(lock) {
            entries[key] ?: run {
                misses++
                return null
            }
        }
        val outcome = entry.parseResult.outcome
        val matches = entry.content == content &&
            entry.configFingerprint == requester.document.fingerprint &&
            entry.mode == mode &&
            outcome.requestedPhase == phase
        // Validation can call a strategy or read the ownership fence. Keep it outside the LRU monitor
        // and only return the same entry if it is still installed after validation.
        val current = matches && entry.locatorProof?.isCurrent() != false
        if (!current || (outcome.achievedPhase < phase && entry.fallback?.canServe(requester) != true)) {
            synchronized(lock) { misses++ }
            return null
        }
        return synchronized(lock) {
            val result = entries[key]?.takeIf { it === entry }?.parseResult
            if (result != null) hits++ else misses++
            result
        }
    }

    /** Source and classpath validation may block. Never perform it under the LRU monitor. */
    internal fun scriptAction(uri: URI, result: ParseResult, checkCancelled: () -> Unit): ScriptAction {
        val key = CacheKey(uri)
        val entry = synchronized(lock) { entries[key] }
        if (entry?.parseResult !== result) return ScriptAction.STALE
        val proof = entry.canonicalScriptProof ?: return ScriptAction.RECOVER
        val current = proof.isCurrent(checkCancelled) && synchronized(lock) { entries[key] === entry }
        return if (current) ScriptAction.REUSE else ScriptAction.STALE
    }

    /** Select only the exact proof-bearing legacy script entry; I/O stays outside the LRU monitor. */
    internal fun verifiedScriptOutline(request: CapturedCompilation): VerifiedScriptOutline? {
        val key = CacheKey(request.uri)
        val entry = synchronized(lock) { entries[key] }?.takeIf {
            it.content == request.content && it.mode == request.mode &&
                it.parseResult.outcome.requestedPhase == request.phase
        } ?: return null
        val proof = entry.canonicalScriptProof
        val outline = entry.canonicalScriptOutline
        if (proof == null || outline == null) return null
        val parsed = entry.parseResult
        val partial = parsed.ast == null || !parsed.isSuccessful || parsed.outcome.isDegraded ||
            parsed.outcome.achievedPhase < request.phase
        return VerifiedScriptOutline(outline, partial) { checkCancelled ->
            checkCancelled()
            val installed = synchronized(lock) { entries[key] === entry }
            installed && proof.canServe(request, checkCancelled) && synchronized(lock) { entries[key] === entry }
        }
    }

    internal fun getOwned(uri: URI): OwnedSnapshot? = synchronized(lock) {
        entries[CacheKey(uri, owned = true)]?.owned
    }

    /** A slower producer cannot evict a newer result that arrived since its initial cache lookup. */
    internal fun storeSnapshot(value: OwnedSnapshot, previous: OwnedSnapshot?): List<ParseResult>? =
        synchronized(lock) {
            val capture = value.capture
            val key = CacheKey(capture.uri, owned = true)
            if (entries[key]?.owned !== previous) return@synchronized null
            val parsed = value.snapshot.parseResult
            store(key, CachedParse(capture.content, parsed, capture.context.fingerprint, capture.mode, value))
        }

    /**
     * The entry for [uri] with the source it was compiled from, if it was compiled under [configFingerprint].
     * For readers without the current text; the entry itself must be retired when that text changes.
     */
    fun getWithContent(uri: URI, configFingerprint: String): Pair<String, ParseResult>? {
        val key = CacheKey(uri)
        val entry = synchronized(lock) {
            entries[key] ?: run {
                misses++
                return null
            }
        }
        if (entry.configFingerprint != configFingerprint || entry.locatorProof?.isCurrent() == false) {
            synchronized(lock) { misses++ }
            return null
        }
        return synchronized(lock) {
            val result = entries[key]?.takeIf { it === entry }?.let { it.content to it.parseResult }
            if (result != null) hits++ else misses++
            result
        }
    }

    /**
     * Stores a parse result with its content and configuration fingerprint.
     */
    fun put(uri: URI, content: String, parseResult: ParseResult, configFingerprint: String) {
        putForCompile(uri, CachedParse(content, parseResult, configFingerprint, null))
            .closeClassLoadersQuietly(cacheLogger)
    }

    fun invalidate(uri: URI) {
        detach(uri).closeClassLoadersQuietly(cacheLogger)
    }

    fun clear() {
        detach(null).closeClassLoadersQuietly(cacheLogger)
    }

    /**
     * Removes [uri]'s entries, or swaps in a fresh empty map in O(1) when [uri] is null (#1342),
     * returning detached results so callers close their classloaders outside locks and fences.
     */
    internal fun detach(uri: URI?): List<ParseResult> = synchronized(lock) {
        if (uri == null) {
            val old = entries
            entries = newCacheEntries()
            old.values.map { it.parseResult }
        } else {
            buildList(2) {
                entries.remove(CacheKey(uri))?.let { add(it.parseResult) }
                entries.remove(CacheKey(uri, owned = true))?.let { add(it.parseResult) }
            }
        }
    }

    /** Snapshot of the cached URIs, least recently used first. */
    fun keys(): Set<URI> = synchronized(lock) { entries.keys.mapTo(LinkedHashSet()) { it.uri } }

    /** Changes the cap and evicts immediately if the cache is now over it. */
    fun resize(newMaxEntries: Int) {
        val evicted = synchronized(lock) {
            cap.set(newMaxEntries.coerceAtLeast(1))
            val victims = mutableListOf<ParseResult>()
            evictOverflow(keep = null, retained = null, evicted = victims)
            victims
        }
        evicted.closeClassLoadersQuietly(cacheLogger)
    }

    fun getStatistics(): Map<String, Any> = synchronized(lock) {
        mapOf(
            "cachedResults" to entries.size,
            "maxEntries" to maxEntries,
            "hits" to hits,
            "misses" to misses,
            "evictions" to evictions,
        )
    }

    internal fun putForCompile(uri: URI, entry: CachedParse): List<ParseResult> = synchronized(lock) {
        store(CacheKey(uri), entry)
    }

    /** Keep the newest result available even when open legacy results already fill the cache. */
    private fun store(key: CacheKey, entry: CachedParse): List<ParseResult> {
        val retired = mutableListOf<ParseResult>()
        val previous = entries.put(key, entry)
        if (previous != null && previous.parseResult !== entry.parseResult) {
            retired += previous.parseResult
        }
        evictOverflow(keep = key, retained = entry.parseResult, evicted = retired)
        return retired
    }

    /**
     * Must be called holding the monitor. Evicts closed entries other than [keep], least recently used
     * first. The cap is soft: open documents and [keep] are never evicted, even if they exceed it.
     */
    private fun evictOverflow(keep: CacheKey?, retained: ParseResult?, evicted: MutableList<ParseResult>) {
        if (entries.size <= maxEntries) return
        val candidates = entries.entries.iterator()
        while (entries.size > maxEntries && candidates.hasNext()) {
            val (key, value) = candidates.next()
            if (key != keep && (key.owned || !isOpen(key.uri))) {
                candidates.remove()
                evictions++
                if (value.parseResult !== retained) {
                    evicted += value.parseResult
                }
            }
        }
    }

    companion object {
        /** Default cap: a working set of open files plus recently navigated ones, not the workspace. */
        const val DEFAULT_MAX_ENTRIES = 300
    }
}

private const val CACHE_INITIAL_CAPACITY = 64
private const val CACHE_LOAD_FACTOR = 0.75f
private val cacheLogger = KotlinLogging.logger {}

private fun newCacheEntries() = LinkedHashMap<CacheKey, CachedParse>(CACHE_INITIAL_CAPACITY, CACHE_LOAD_FACTOR, true)
