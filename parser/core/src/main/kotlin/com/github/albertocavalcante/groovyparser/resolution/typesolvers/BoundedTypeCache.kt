// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.resolution.typesolvers

/**
 * Thread-safe bounded LRU cache for type solver lookups.
 *
 * Computation in [getOrPut] runs outside the internal lock so child solvers or classloaders
 * cannot deadlock or block concurrent cache reads.
 */
internal class BoundedTypeCache<K : Any, V : Any>(private val maxSize: Int) {
    init {
        require(maxSize > 0) { "maxSize must be positive, got $maxSize" }
    }

    private val lock = Any()
    private val entries = object : LinkedHashMap<K, V>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > maxSize
    }

    operator fun get(key: K): V? = synchronized(lock) { entries[key] }

    operator fun set(key: K, value: V) {
        synchronized(lock) {
            entries[key] = value
        }
    }

    fun getOrPut(key: K, compute: () -> V): V {
        get(key)?.let { return it }
        val computed = compute()
        return synchronized(lock) {
            entries.putIfAbsent(key, computed) ?: computed
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    val size: Int
        get() = synchronized(lock) { entries.size }

    private companion object {
        const val INITIAL_CAPACITY = 64
        const val LOAD_FACTOR = 0.75f
    }
}
