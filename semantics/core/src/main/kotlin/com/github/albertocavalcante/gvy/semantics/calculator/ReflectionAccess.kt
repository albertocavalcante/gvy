// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.calculator

import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

internal object ReflectionAccess {

    internal const val MAX_ENTRIES_PER_CLASS = 128

    private class MemberCache {
        val methods = ConcurrentHashMap<String, CachedMethod>()
        val fields = ConcurrentHashMap<String, CachedField>()
    }

    private sealed interface CachedMethod {
        data class Found(val method: Method) : CachedMethod
        data object Missing : CachedMethod
    }

    private sealed interface CachedField {
        data class Found(val field: Field) : CachedField
        data object Missing : CachedField
    }

    // ClassValue keeps reflective metadata weakly tied to each Class<*> so unloaded classloaders
    // are never pinned in a JVM-global cache, and member lookups stay lock-free.
    private val cacheByClass = object : ClassValue<MemberCache>() {
        override fun computeValue(type: Class<*>): MemberCache = MemberCache()
    }

    fun invokeNoArg(target: Any, methodName: String): Any? {
        val method = resolveMethod(target::class.java, methodName) ?: return null
        return try {
            method.invoke(target)
        } catch (expected: InvocationTargetException) {
            val cause = expected.cause
            if (cause is Error) throw cause
            null
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun getField(target: Any, fieldName: String): Any? {
        val field = resolveField(target::class.java, fieldName) ?: return null
        return try {
            field.get(target)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun getProperty(target: Any, propertyName: String): Any? {
        if (propertyName.isEmpty()) return null

        // Simple JavaBeans-style getter resolution: getXxx.
        // This is sufficient for Groovy AST node access patterns used here; it does not attempt to
        // handle acronym edge-cases like url -> getURL.
        val getterName = "get" + propertyName.replaceFirstChar { it.uppercase() }
        return invokeNoArg(target, getterName) ?: getField(target, propertyName)
    }

    fun getStringProperty(target: Any, propertyName: String): String? = getProperty(target, propertyName) as? String

    fun getStringFromGetterOrField(target: Any, getterName: String, fieldName: String): String? {
        val fromGetter = invokeNoArg(target, getterName) as? String
        if (fromGetter != null) return fromGetter
        return getField(target, fieldName) as? String
    }

    fun getListFromGetterOrField(target: Any, getterName: String, fieldName: String): List<Any>? {
        val fromGetter = invokeNoArg(target, getterName)
        if (fromGetter is List<*>) return fromGetter.filterNotNull()

        val fromField = getField(target, fieldName)
        if (fromField is List<*>) return fromField.filterNotNull()

        return null
    }

    internal fun clearCacheForTest(type: Class<*>) {
        cacheByClass.remove(type)
    }

    internal fun cachedMethodCountForTest(type: Class<*>): Int = cacheByClass.get(type).methods.size

    internal fun cachedFieldCountForTest(type: Class<*>): Int = cacheByClass.get(type).fields.size

    private fun resolveMethod(type: Class<*>, methodName: String): Method? {
        val cache = cacheByClass.get(type)
        cache.methods[methodName]?.let { return (it as? CachedMethod.Found)?.method }

        val resolved = try {
            CachedMethod.Found(type.getMethod(methodName))
        } catch (_: NoSuchMethodException) {
            CachedMethod.Missing
        } catch (_: SecurityException) {
            CachedMethod.Missing
        }

        val stored = synchronized(cache.methods) {
            cache.methods[methodName] ?: resolved.also {
                if (cache.methods.size < MAX_ENTRIES_PER_CLASS) {
                    cache.methods[methodName] = it
                }
            }
        }
        return (stored as? CachedMethod.Found)?.method
    }

    private fun resolveField(type: Class<*>, fieldName: String): Field? {
        val cache = cacheByClass.get(type)
        cache.fields[fieldName]?.let { return (it as? CachedField.Found)?.field }

        val resolved = try {
            val field = type.getDeclaredField(fieldName)
            if (field.trySetAccessible()) {
                CachedField.Found(field)
            } else {
                CachedField.Missing
            }
        } catch (_: NoSuchFieldException) {
            CachedField.Missing
        } catch (_: SecurityException) {
            CachedField.Missing
        }

        val stored = synchronized(cache.fields) {
            cache.fields[fieldName] ?: resolved.also {
                if (cache.fields.size < MAX_ENTRIES_PER_CLASS) {
                    cache.fields[fieldName] = it
                }
            }
        }
        return (stored as? CachedField.Found)?.field
    }
}
