// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.semantics.native.displayParameterTypes
import io.github.oshai.kotlinlogging.KotlinLogging
import java.lang.reflect.Modifier
import java.util.Collections

interface ClasspathReflection {
    fun getMethods(className: String): List<ReflectedMethod>

    fun getFields(className: String): List<ReflectedField>

    fun loadClass(className: String): Class<*>?
}

data class ReflectedField(
    val name: String,
    val type: String,
    val isStatic: Boolean,
    val isPublic: Boolean,
    val isFinal: Boolean,
    val declaringClass: String,
)

class JvmClasspathReflection(private val classLoaderProvider: () -> ClassLoader) : ClasspathReflection {
    private val logger = KotlinLogging.logger {}

    override fun getMethods(className: String): List<ReflectedMethod> =
        reflect(className, fallback = emptyList(), METHODS_CACHE::get)

    override fun getFields(className: String): List<ReflectedField> =
        reflect(className, fallback = emptyList(), FIELDS_CACHE::get)

    override fun loadClass(className: String): Class<*>? = reflect(className, fallback = null) { it }

    /** Runs [block] on [className] from the current loader; a failure degrades to [fallback] through [recover]. */
    private inline fun <T> reflect(className: String, fallback: T, block: (Class<*>) -> T): T {
        val loader = classLoaderProvider()
        return runCatching { block(loader.loadClass(className)) }
            .getOrElse { failure -> recover(loader, className, failure, fallback) }
    }

    /**
     * Degrades a failed lookup of [className] to [fallback], logging it so an empty result is never silent (#2596).
     * A class absent from the project classpath is routine (callers probe candidate names) and logs at debug. A class
     * that fails to link is recorded on its [ProjectClassLoader], which warns once per classpath and logs each failure
     * at debug; another loader reports it through [reportIncompleteReflection]. Any other exception is an error. Other
     * [Error]s propagate.
     */
    private fun <T> recover(loader: ClassLoader, className: String, failure: Throwable, fallback: T): T =
        when (failure) {
            is ClassNotFoundException -> {
                logger.debug { "Class not found on the project classpath: $className" }
                fallback
            }

            is LinkageError -> {
                val failures = (loader as? ProjectClassLoader)?.linkageFailures
                if (failures != null) {
                    failures.record(className, failure)
                } else {
                    reportIncompleteReflection("class $className", failure)
                }
                fallback
            }

            is Exception -> {
                logger.error(failure) { "Error reflecting on class $className" }
                fallback
            }

            else -> throw failure
        }

    private companion object {
        // Attached to each loaded Class<*> via ClassValue so entries automatically disappear when a ProjectClassLoader
        // is closed and unloaded, while avoiding repeated Method[]/Field[] reflection cloning on hot requests.
        private val METHODS_CACHE = object : ClassValue<List<ReflectedMethod>>() {
            override fun computeValue(clazz: Class<*>): List<ReflectedMethod> = Collections.unmodifiableList(
                filterUserVisibleMethods(clazz.methods).map { method ->
                    ReflectedMethod(
                        name = method.name,
                        returnType = method.returnType.simpleName,
                        parameters = method.parameterTypes.map { it.simpleName },
                        parameterNames = method.parameters.map { it.name },
                        isStatic = Modifier.isStatic(method.modifiers),
                        isPublic = Modifier.isPublic(method.modifiers),
                        doc = "JDK/Classpath method from ${clazz.simpleName}",
                        declaringClass = method.declaringClass.name,
                        displayParameters = method.displayParameterTypes(),
                        qualifiedParameters = method.parameterTypes.map { it.typeName },
                        isVarArgs = method.isVarArgs,
                    )
                },
            )
        }

        private val FIELDS_CACHE = object : ClassValue<List<ReflectedField>>() {
            override fun computeValue(clazz: Class<*>): List<ReflectedField> = Collections.unmodifiableList(
                clazz.fields.map { field ->
                    ReflectedField(
                        name = field.name,
                        type = field.type.simpleName,
                        isStatic = Modifier.isStatic(field.modifiers),
                        isPublic = Modifier.isPublic(field.modifiers),
                        isFinal = Modifier.isFinal(field.modifiers),
                        declaringClass = field.declaringClass.name,
                    )
                },
            )
        }
    }
}

private fun filterUserVisibleMethods(methods: Array<java.lang.reflect.Method>): List<java.lang.reflect.Method> {
    val nonSyntheticByKey = methods
        .filter { !it.isSynthetic && !it.isBridge }
        .groupBy { it.name to it.parameterCount }
    return methods.filter { method ->
        when {
            !method.isSynthetic && !method.isBridge -> true
            !method.isBridge -> false
            else -> !isShadowedBridge(method, nonSyntheticByKey[method.name to method.parameterCount].orEmpty())
        }
    }
}

private fun isShadowedBridge(bridge: java.lang.reflect.Method, peers: List<java.lang.reflect.Method>): Boolean =
    peers.any { peer ->
        Modifier.isStatic(peer.modifiers) == Modifier.isStatic(bridge.modifiers) &&
            bridge.returnType.isAssignableFrom(peer.returnType) &&
            bridge.parameterTypes.indices.all { index ->
                bridge.parameterTypes[index].isAssignableFrom(peer.parameterTypes[index])
            }
    }

private val safeReflectionLogger = KotlinLogging.logger {}

/**
 * Runs reflection on a class from the user's classpath. A missing dependency type, or a loader closed by a
 * classpath update while the caller still held the class, surfaces as a [LinkageError] (e.g.
 * `NoClassDefFoundError`) or [TypeNotPresentException]: degrade to [fallback] and log at debug instead of
 * failing the request.
 */
internal inline fun <T> reflectSafely(crossinline what: () -> String, fallback: T, block: () -> T): T = try {
    block()
} catch (error: LinkageError) {
    reportIncompleteReflection(what(), error)
    fallback
} catch (error: TypeNotPresentException) {
    reportIncompleteReflection(what(), error)
    fallback
}

// Bounded: past the cap further distinct failures stay at debug instead of growing the set.
private const val MAX_WARNED_REFLECTION = 1024
private val warnedReflection = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

/**
 * A missing class (a dependency absent, or its loader closed) is expected and logged at debug. Other linkage
 * failures (IncompatibleClassChangeError, ExceptionInInitializerError) point at a broken classpath: warn once.
 */
internal fun reportIncompleteReflection(what: String, error: Throwable) {
    if (error is NoClassDefFoundError || error is TypeNotPresentException) {
        safeReflectionLogger.debug(error) { "Incomplete classpath reflection: $what" }
    } else if (warnedReflection.size < MAX_WARNED_REFLECTION && warnedReflection.add(what)) {
        safeReflectionLogger.warn(error) { "Classpath reflection failed: $what" }
    } else {
        safeReflectionLogger.debug(error) { "Classpath reflection failed: $what" }
    }
}
