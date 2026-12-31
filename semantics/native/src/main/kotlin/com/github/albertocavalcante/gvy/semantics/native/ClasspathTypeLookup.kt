// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

/**
 * Checks whether a fully qualified type name exists on a classpath.
 */
fun interface ClasspathTypeLookup {
    /**
     * Returns `true` if a class or interface with the given [fqn] can be resolved.
     */
    fun exists(fqn: String): Boolean

    companion object {
        const val DEFAULT_MAX_CACHE_SIZE: Int = 8_192

        /** A lookup that resolves no types. */
        val NONE: ClasspathTypeLookup = ClasspathTypeLookup { false }

        /**
         * Creates a cached [ClasspathTypeLookup] backed by [classLoader].
         *
         * @param classLoader ClassLoader used to probe for types
         * @param jreOnly If `true`, only types in `java.`, `javax.`, and `groovy.` packages are resolved
         * @param maxCacheSize Maximum number of lookup results retained in the bounded LRU cache
         */
        fun fromClassLoader(
            classLoader: ClassLoader,
            jreOnly: Boolean = false,
            maxCacheSize: Int = DEFAULT_MAX_CACHE_SIZE,
        ): ClasspathTypeLookup {
            require(maxCacheSize > 0) { "maxCacheSize must be positive, got $maxCacheSize" }
            return ClassLoaderTypeLookup(classLoader, jreOnly, maxCacheSize)
        }

        /**
         * Creates a cached [ClasspathTypeLookup] restricted to JRE and Groovy runtime packages.
         */
        fun jre(classLoader: ClassLoader = ClasspathTypeLookup::class.java.classLoader): ClasspathTypeLookup =
            fromClassLoader(classLoader, jreOnly = true)
    }
}

private class ClassLoaderTypeLookup(
    private val classLoader: ClassLoader,
    private val jreOnly: Boolean,
    private val maxCacheSize: Int,
) : ClasspathTypeLookup {
    private val lock = Any()
    private val cache = object : LinkedHashMap<String, Boolean>(INITIAL_CACHE_CAPACITY, CACHE_LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean = size > maxCacheSize
    }

    override fun exists(fqn: String): Boolean {
        if (jreOnly && !isJreClass(fqn)) return false
        synchronized(lock) { cache[fqn] }?.let { return it }
        val resolved = loadExists(fqn)
        return synchronized(lock) {
            cache.putIfAbsent(fqn, resolved) ?: resolved
        }
    }

    @Suppress("SwallowedException")
    private fun loadExists(fqn: String): Boolean = try {
        classLoader.loadClass(fqn)
        true
    } catch (e: ClassNotFoundException) {
        false
    } catch (e: NoClassDefFoundError) {
        false
    }

    private fun isJreClass(fqn: String): Boolean = fqn.startsWith("java.") ||
        fqn.startsWith("javax.") ||
        fqn.startsWith("groovy.")

    override fun toString(): String = "ClassLoaderTypeLookup(jreOnly=$jreOnly)"

    private companion object {
        const val INITIAL_CACHE_CAPACITY = 64
        const val CACHE_LOAD_FACTOR = 0.75f
    }
}
