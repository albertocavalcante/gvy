// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.providers.hover.ClassFileClassNodes
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CachingPerfFixesTest {
    @Test
    fun `ClassFileClassNodes caches decompiled nodes per class`() {
        val first = assertNotNull(ClassFileClassNodes.of(ArrayList::class.java))
        val second = assertNotNull(ClassFileClassNodes.of(ArrayList::class.java))
        assertSame(first, second)
    }

    @Test
    fun `JvmClasspathReflection caches reflected methods and fields per loaded class`() {
        val reflection = JvmClasspathReflection { ClassLoader.getSystemClassLoader() }
        val methods1 = reflection.getMethods("java.lang.String")
        val methods2 = reflection.getMethods("java.lang.String")
        val fields1 = reflection.getFields("java.lang.Integer")
        val fields2 = reflection.getFields("java.lang.Integer")

        assertTrue(methods1.isNotEmpty())
        assertTrue(fields1.isNotEmpty())
        assertSame(methods1, methods2)
        assertSame(fields1, fields2)
    }

    @Test
    fun `GroovyGdkProvider caches per-type hierarchy lookups and resets on classpath change`() {
        val delegate = JvmClasspathReflection { ClassLoader.getSystemClassLoader() }
        var arrayListLoads = 0
        val countingReflection = object : ClasspathReflection by delegate {
            override fun loadClass(className: String): Class<*>? {
                if (className == "java.util.ArrayList") arrayListLoads++
                return delegate.loadClass(className)
            }
        }
        val provider = GroovyGdkProvider(ClasspathService(reflectionProvider = countingReflection))
        provider.initialize()

        val first = provider.getMethodsForType("java.util.ArrayList")
        val second = provider.getMethodsForType("java.util.ArrayList")
        assertSame(first, second)
        assertTrue(arrayListLoads == 1, "Expected 1 loadClass call for cached type, got $arrayListLoads")

        provider.onClasspathChanged()
        val afterReload = provider.getMethodsForType("java.util.ArrayList")
        assertNotSame(first, afterReload)
        assertTrue(arrayListLoads == 2, "Expected fresh loadClass after classpath change, got $arrayListLoads")
    }
}
