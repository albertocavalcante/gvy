// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.common.cache.ThreadSafeLRUCache
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.sources.GroovySourceResolver
import com.github.albertocavalcante.gvy.gls.sources.GroovySourceResolver.Companion.GDK_CLASSES
import com.github.albertocavalcante.gvy.semantics.native.displayParameterTypes
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Modifier
import java.util.Collections

/** Target type to its GDK methods, for example `java.util.List` to `each`, `collect` and the rest. */
private typealias GdkIndex = Map<String, List<QualifiedGdkMethod>>

/** One immutable classpath GDK index plus bounded per-type caches that expire on classpath reload. */
private class GdkSnapshot(val byType: GdkIndex, maxTypeCacheEntries: Int) {
    val qualifiedByType = ThreadSafeLRUCache<String, List<QualifiedGdkMethod>>(maxTypeCacheEntries)
    val displayByType = ThreadSafeLRUCache<String, List<GdkExtensionMethod>>(maxTypeCacheEntries)
    val objectOnlyQualified: List<QualifiedGdkMethod> = Collections.unmodifiableList(
        byType["java.lang.Object"].orEmpty().distinctBy { it.display.name to it.qualifiedParameters },
    )
    val objectOnlyDisplay: List<GdkExtensionMethod> = Collections.unmodifiableList(
        byType["java.lang.Object"].orEmpty().map { it.display }.distinctBy { it.signatureKey() },
    )
}

private fun GdkExtensionMethod.signatureKey(): String = "$name(${parameterTypes.joinToString(",")})"

/**
 * Provides Groovy GDK methods (extension methods like .each, .collect) for types.
 * Scans all GDK classes defined in [GroovySourceResolver.GDK_CLASSES].
 *
 * Now uses GroovySourceResolver to extract real parameter names from Groovy source JARs
 * instead of relying on reflection which provides synthetic names like "arg0", "arg1".
 *
 * Each index is built whole before any lookup reads it, and is rebuilt when the classpath changes: a lookup sees
 * a complete index, the previous one or the new one, and waits if the one it reads is still being built.
 */
class GroovyGdkProvider internal constructor(
    private val classpathService: ClasspathService,
    private val groovySourceResolver: GroovySourceResolver?,
    private val maxTypeCacheEntries: Int,
) {
    constructor(
        classpathService: ClasspathService,
        groovySourceResolver: GroovySourceResolver? = null,
    ) : this(classpathService, groovySourceResolver, DEFAULT_MAX_TYPE_CACHE_ENTRIES)

    private val logger = KotlinLogging.logger {}

    internal val displayCacheSize: Int
        get() = index().displayByType.size()

    internal val qualifiedCacheSize: Int
        get() = index().qualifiedByType.size()

    // The index for the current classpath; a classpath change installs a fresh one
    private val currentIndex = SharedValue(newIndex())

    // The source resolver reads the server's own Groovy, not the classpath, so the first build initializes it, once
    private val readySourceResolver: GroovySourceResolver? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        groovySourceResolver?.also { resolver ->
            // Note: runBlocking is intentional here - the index must be complete
            // before the provider is usable.
            // Moving to async would require significant refactoring of callers.
            @Suppress("RunBlockingInProduction")
            runBlocking {
                val success = resolver.initialize()
                if (success) {
                    logger.info { "Successfully initialized Groovy source resolver for parameter names" }
                } else {
                    logger.warn { "Failed to initialize Groovy source resolver, will use reflection-based names" }
                }
            }
        }
    }

    /**
     * Builds the GDK index for the current classpath if no call has built it yet, and returns once it is complete.
     * Lookups build it on first use too, so this only moves the build off the request path.
     */
    fun initialize() {
        index()
    }

    /**
     * Replaces the GDK index with one built from the current classpath, and returns once it is complete. Call it after
     * every [ClasspathService.updateClasspath]. GDK classes load from the workspace's own Groovy when its classpath
     * has one, so the index matches the Groovy the project compiles against: `DateGroovyMethods` is in Groovy 3 and
     * not in Groovy 4. Only a classpath without Groovy gets the server's Groovy core (see [ProjectClassLoader]). A
     * lookup that starts before the swap finishes on the previous index; one that starts after it waits for the new
     * one.
     */
    fun onClasspathChanged() {
        currentIndex.set(newIndex())
        index()
    }

    /**
     * The current complete index. Built by its first caller; callers that arrive during the build wait for it. A lookup
     * reads it once and passes it down, so every type it reads comes from the same index.
     */
    private fun index(): GdkSnapshot = currentIndex.value.value

    private fun newIndex(): Lazy<GdkSnapshot> =
        lazy(LazyThreadSafetyMode.SYNCHRONIZED) { GdkSnapshot(buildIndex(), maxTypeCacheEntries) }

    /**
     * Indexes every class in [GDK_CLASSES] into a map nothing else can see until it is complete. A class that fails
     * to link is left out instead of failing the build. A source resolver, when given, is initialized by the first
     * build only. Production passes none; if one is ever wired, that build, and the lookups waiting on it, wait for
     * its source download (#2398).
     */
    private fun buildIndex(): GdkIndex {
        val resolver = readySourceResolver
        val methodsByType = mutableMapOf<String, MutableList<QualifiedGdkMethod>>()
        // Use the same GDK classes as GroovySourceResolver for consistency
        // This ensures parameter names from sources match the methods we index
        GDK_CLASSES.forEach { className ->
            indexGdkClass(className, resolver, methodsByType)
        }

        logger.info { "Initialized GDK Provider with ${methodsByType.size} target types" }
        return methodsByType
    }

    /** Adds the GDK methods of [className] to [into], with [resolver]'s parameter names. A failed link adds nothing. */
    private fun indexGdkClass(
        className: String,
        resolver: GroovySourceResolver?,
        into: MutableMap<String, MutableList<QualifiedGdkMethod>>,
    ) {
        reflectSafely({ "GDK class $className" }, Unit) {
            val clazz = classpathService.loadClass(className) ?: return@reflectSafely

            // GDK methods are always public static
            val methods = clazz.methods.filter {
                Modifier.isPublic(it.modifiers) && Modifier.isStatic(it.modifiers) && it.parameterCount > 0
            }

            val found = methods.map { method ->
                // The first parameter is the "self" type (the type being extended)
                val selfType = method.parameterTypes[0].name // Full qualified name

                // Parameters excluding the first one (self)
                val parameterTypes = method.parameterTypes.drop(1).map { it.simpleName }

                // Try to get real parameter names from source resolver first
                val parameterNames = resolver?.getParameterNames(
                    clazz.simpleName,
                    method.name,
                    parameterTypes,
                ) ?: method.parameters.drop(1).map { it.name } // Fallback to reflection

                val declaringOwner = method.declaringClass
                val methodInfo = GdkExtensionMethod(
                    name = method.name,
                    returnType = method.returnType.simpleName,
                    parameterTypes = parameterTypes,
                    parameterNames = parameterNames,
                    originClass = declaringOwner.simpleName,
                    doc = "Groovy GDK method from ${declaringOwner.simpleName}",
                    displayParameterTypes = method.displayParameterTypes().drop(1),
                    qualifiedOriginClass = declaringOwner.name,
                )

                // Also index by simple name for looser matching if needed, or interfaces
                // e.g. List -> Collection -> Iterable
                // For now, we just index the exact type.
                // Enhancing this to walk the hierarchy (e.g. if I have an ArrayList, show Collection extensions)
                // will be done in the lookup phase.
                selfType to QualifiedGdkMethod(
                    display = methodInfo,
                    qualifiedParameters = method.parameterTypes.drop(1).map { it.typeName },
                    selfType = method.parameterTypes[0].typeName,
                )
            }
            // Added only once the whole class has been read, so a class that fails partway adds nothing
            found.forEach { (selfType, method) -> into.getOrPut(selfType) { mutableListOf() }.add(method) }
        }
    }

    /**
     * Returns GDK methods available for a specific type.
     * Handles class hierarchy (e.g. Iterable methods are available on List).
     * Unknown receiver types share a single Object-only list without populating the per-type cache.
     */
    fun getMethodsForType(className: String): List<GdkExtensionMethod> {
        val snapshot = index()
        if (className == JAVA_LANG_OBJECT) return snapshot.objectOnlyDisplay
        return snapshot.displayByType.get(className) ?: resolveDisplayMethods(snapshot, className)
    }

    /**
     * Like [getMethodsForType], but keeps each overload's qualified erased parameter types beside its
     * simple-name display so callers can de-duplicate against source members exactly.
     */
    internal fun getQualifiedMethodsForType(className: String): List<QualifiedGdkMethod> {
        val snapshot = index()
        if (className == JAVA_LANG_OBJECT) return snapshot.objectOnlyQualified
        return snapshot.qualifiedByType.get(className) ?: resolveQualifiedMethods(snapshot, className)
    }

    private fun resolveDisplayMethods(snapshot: GdkSnapshot, className: String): List<GdkExtensionMethod> {
        val resolved = resolveTypeMethods(snapshot.byType, className)
        if (!resolved.known && resolved.methods.isEmpty()) return snapshot.objectOnlyDisplay
        val computed = if (resolved.methods.isEmpty()) {
            snapshot.objectOnlyDisplay
        } else {
            Collections.unmodifiableList(
                (resolved.methods + snapshot.objectOnlyQualified).map { it.display }.distinctBy { it.signatureKey() },
            )
        }
        snapshot.displayByType.put(className, computed)
        return computed
    }

    private fun resolveQualifiedMethods(snapshot: GdkSnapshot, className: String): List<QualifiedGdkMethod> {
        val resolved = resolveTypeMethods(snapshot.byType, className)
        if (!resolved.known && resolved.methods.isEmpty()) return snapshot.objectOnlyQualified
        val computed = if (resolved.methods.isEmpty()) {
            snapshot.objectOnlyQualified
        } else {
            Collections.unmodifiableList(
                (resolved.methods + snapshot.objectOnlyQualified)
                    .distinctBy { it.display.name to it.qualifiedParameters },
            )
        }
        snapshot.qualifiedByType.put(className, computed)
        return computed
    }

    /**
     * Qualified GDK methods for several types at once (a receiver and its binary ancestors), de-duplicated
     * by name and erased parameters. The Object extensions are appended once, not once per type.
     */
    internal fun getQualifiedMethodsForTypes(classNames: List<String>): List<QualifiedGdkMethod> {
        val snapshot = index().byType
        val results = mutableListOf<QualifiedGdkMethod>()
        classNames.distinct().forEach { snapshot.collectTypeMethods(results, it) }
        snapshot.appendCachedMethods(results, JAVA_LANG_OBJECT)
        return results.distinctBy { it.display.name to it.qualifiedParameters }
    }

    private class ResolvedTypeMethods(val known: Boolean, val methods: List<QualifiedGdkMethod>)

    private fun resolveTypeMethods(snapshot: GdkIndex, className: String): ResolvedTypeMethods {
        val results = mutableListOf<QualifiedGdkMethod>()
        snapshot.appendCachedMethods(results, className)
        val clazz = classpathService.loadClass(className)
        if (clazz != null) {
            snapshot.appendCachedMethodsFromHierarchy(results, clazz)
            return ResolvedTypeMethods(known = true, methods = results)
        }
        snapshot.appendFallbackMethods(results, className)
        return ResolvedTypeMethods(known = results.isNotEmpty(), methods = results)
    }

    private fun GdkIndex.collectTypeMethods(results: MutableList<QualifiedGdkMethod>, className: String) {
        if (className != JAVA_LANG_OBJECT) appendCachedMethods(results, className)

        val clazz = classpathService.loadClass(className)
        if (clazz != null) {
            appendCachedMethodsFromHierarchy(results, clazz)
        } else {
            appendFallbackMethods(results, className)
        }
    }

    private fun GdkIndex.appendCachedMethods(results: MutableList<QualifiedGdkMethod>, className: String) {
        this[className]?.let(results::addAll)
    }

    private fun GdkIndex.appendCachedMethodsFromHierarchy(results: MutableList<QualifiedGdkMethod>, clazz: Class<*>) {
        collectHierarchyTypes(clazz).forEach { parent ->
            if (parent.name != JAVA_LANG_OBJECT) {
                appendCachedMethods(results, parent.name)
            }
        }
    }

    /** Every superclass and every interface reachable through any chain (`ArrayList` -> `Collection` -> `Iterable`). */
    private fun collectHierarchyTypes(clazz: Class<*>): Sequence<Class<*>> = sequence {
        val seen = mutableSetOf<Class<*>>()
        val pending = ArrayDeque<Class<*>>()
        pending.addLast(clazz)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            for (parent in current.interfaces) {
                if (seen.add(parent)) {
                    yield(parent)
                    pending.addLast(parent)
                }
            }
            current.superclass?.let { superClass ->
                if (seen.add(superClass)) {
                    yield(superClass)
                    pending.addLast(superClass)
                }
            }
        }
    }

    private fun GdkIndex.appendFallbackMethods(results: MutableList<QualifiedGdkMethod>, className: String) {
        when (className) {
            in FALLBACK_LIST_TYPES -> {
                appendCachedMethods(results, JAVA_UTIL_LIST)
                appendCachedMethods(results, JAVA_UTIL_COLLECTION)
                appendCachedMethods(results, JAVA_LANG_ITERABLE)
            }

            JAVA_LANG_STRING -> appendCachedMethods(results, JAVA_LANG_CHAR_SEQUENCE)
        }
    }

    private companion object {
        private const val DEFAULT_MAX_TYPE_CACHE_ENTRIES = 1_024
        private const val JAVA_LANG_OBJECT = "java.lang.Object"
        private const val JAVA_LANG_STRING = "java.lang.String"
        private const val JAVA_LANG_CHAR_SEQUENCE = "java.lang.CharSequence"
        private const val JAVA_LANG_ITERABLE = "java.lang.Iterable"
        private const val JAVA_UTIL_LIST = "java.util.List"
        private const val JAVA_UTIL_COLLECTION = "java.util.Collection"

        private val FALLBACK_LIST_TYPES = setOf("java.util.ArrayList", "java.util.LinkedList")
    }
}

/** A GDK method with simple-name display types, its declared self parameter type, and qualified parameter identity. */
internal data class QualifiedGdkMethod(
    val display: GdkExtensionMethod,
    val qualifiedParameters: List<String>,
    val selfType: String = "java.lang.Object",
)

/** Erased simple parameter identities stay separate from source display (`Object[]` versus `Object...`). */
data class GdkExtensionMethod(
    val name: String,
    val returnType: String,
    val parameterTypes: List<String>,
    val parameterNames: List<String>,
    val originClass: String,
    val doc: String,
    val displayParameterTypes: List<String> = parameterTypes,
    val qualifiedOriginClass: String = originClass,
)
