// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.cache

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Statistics for cache usage and performance.
 *
 * @property size Current number of entries in the cache
 * @property maxSize Maximum number of entries allowed in the cache
 * @property hitRate Cache hit rate (0.0 to 1.0), or 0.0 when no lookups have occurred
 * @property hits Total number of cache hits
 * @property misses Total number of cache misses
 */
data class CacheStats(
    val size: Int,
    val maxSize: Int,
    val hitRate: Double,
    val hits: Long = 0L,
    val misses: Long = 0L,
)

/**
 * Thread-safe LRU (Least Recently Used) cache implementation.
 *
 * This cache extends [LRUCache] with thread-safety guarantees using read-write locks.
 * Multiple readers can access the cache concurrently, but write operations are exclusive.
 *
 * Features:
 * - Thread-safe operations
 * - Configurable maximum size
 * - LRU eviction policy
 * - O(1) get/put operations
 * - Efficient concurrent reads
 *
 * Performance considerations:
 * - Read operations (get, size, contains) use shared read locks
 * - Write operations (put, remove, clear) use exclusive write locks
 * - The `get` operation requires a write lock due to LRU access order updates
 *
 * @param maxSize Maximum number of entries to keep in cache
 * @param K The type of keys maintained by this cache
 * @param V The type of mapped values
 */
class ThreadSafeLRUCache<K, V>(maxSize: Int) :
    LRUCache<K, V>(maxSize),
    ThreadSafeCache<K, V> {
    private val lock = ReentrantReadWriteLock()
    private var hits: Long = 0L
    private var misses: Long = 0L

    /**
     * Get value from cache, updating access order.
     *
     * Note: This operation requires a write lock because it updates the access order
     * in the underlying LinkedHashMap.
     */
    override fun get(key: K): V? = lock.write {
        if (super.contains(key)) {
            hits++
            super.get(key)
        } else {
            misses++
            null
        }
    }

    /**
     * Put value in cache, evicting old entries if necessary
     */
    override fun put(key: K, value: V): V? = lock.write { super.put(key, value) }

    override fun getOrPut(key: K, defaultValue: () -> V): V = lock.write {
        val existing = super.get(key)
        if (existing != null) {
            hits++
            existing
        } else {
            misses++
            defaultValue().also { super.put(key, it) }
        }
    }

    /**
     * Remove entry from cache
     */
    override fun remove(key: K): V? = lock.write { super.remove(key) }

    /**
     * Clear all entries
     */
    override fun clear() = lock.write { super.clear() }

    /**
     * Get current cache size
     */
    override fun size(): Int = lock.read { super.size() }

    /**
     * Check if cache contains a key
     */
    override fun contains(key: K): Boolean = lock.read { super.contains(key) }

    /**
     * Check if cache is empty
     */
    override fun isEmpty(): Boolean = lock.read { super.isEmpty() }

    /**
     * Get all keys in access order (least to most recently used)
     */
    override fun keys(): List<K> = lock.read { super.keys() }

    /**
     * Get all values in access order (least to most recently used)
     */
    override fun values(): List<V> = lock.read { super.values() }

    /**
     * Returns an immutable snapshot of the current cache contents.
     */
    override fun snapshot(): Map<K, V> = lock.read { super.snapshot() }

    /**
     * Get cache statistics
     */
    fun getStats(): CacheStats = lock.read {
        val total = hits + misses
        val hitRate = if (total > 0L) hits.toDouble() / total.toDouble() else 0.0
        CacheStats(
            size = super.size(),
            maxSize = maxSize,
            hitRate = hitRate,
            hits = hits,
            misses = misses,
        )
    }
}
