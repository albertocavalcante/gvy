// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.semantics.native.displayParameterTypes
import io.github.oshai.kotlinlogging.KotlinLogging
import java.lang.reflect.Modifier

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

    override fun getMethods(className: String): List<ReflectedMethod> = runCatching {
        val clazz = classLoaderProvider().loadClass(className)
        clazz.methods.map { method ->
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
            )
        }
    }.getOrElse { failure -> recover(className, failure, fallback = emptyList()) }

    override fun getFields(className: String): List<ReflectedField> = runCatching {
        val clazz = classLoaderProvider().loadClass(className)
        clazz.fields.map { field ->
            ReflectedField(
                name = field.name,
                type = field.type.simpleName,
                isStatic = Modifier.isStatic(field.modifiers),
                isPublic = Modifier.isPublic(field.modifiers),
                isFinal = Modifier.isFinal(field.modifiers),
                declaringClass = field.declaringClass.name,
            )
        }
    }.getOrElse { failure -> recover(className, failure, fallback = emptyList()) }

    override fun loadClass(className: String): Class<*>? =
        runCatching { classLoaderProvider().loadClass(className) }
            .getOrElse { failure -> recover(className, failure, fallback = null) }

    /**
     * Degrades a failed lookup of [className] to [fallback], logging it so an empty result is never silent (#2596).
     * A class absent from the project classpath is routine (callers probe candidate names) and logs at debug; a class
     * that fails to link is reported by [reportIncompleteReflection]; any other exception is an error. Other [Error]s
     * propagate.
     */
    private fun <T> recover(className: String, failure: Throwable, fallback: T): T = when (failure) {
        is ClassNotFoundException -> {
            logger.debug { "Class not found on the project classpath: $className" }
            fallback
        }

        is LinkageError -> {
            reportIncompleteReflection("class $className", failure)
            fallback
        }

        is Exception -> {
            logger.error(failure) { "Error reflecting on class $className" }
            fallback
        }

        else -> throw failure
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
