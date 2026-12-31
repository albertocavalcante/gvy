// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClasspathTypeLookupTest {

    @Test
    fun `NONE never resolves any type`() {
        assertFalse(ClasspathTypeLookup.NONE.exists("java.lang.String"))
        assertFalse(ClasspathTypeLookup.NONE.exists("groovy.lang.Closure"))
        assertFalse(ClasspathTypeLookup.NONE.exists("com.example.Missing"))
    }

    @Test
    fun `jre resolves java javax and groovy types but rejects other packages`() {
        val lookup = ClasspathTypeLookup.jre()

        assertTrue(lookup.exists("java.lang.String"))
        assertTrue(lookup.exists("javax.xml.parsers.DocumentBuilder"))
        assertTrue(lookup.exists("groovy.lang.Closure"))
        assertFalse(lookup.exists(ClasspathTypeLookup::class.java.name))
        assertFalse(lookup.exists("java.lang.DefinitelyDoesNotExist"))
    }

    @Test
    fun `fromClassLoader with jreOnly false resolves project and JRE classes`() {
        val lookup = ClasspathTypeLookup.fromClassLoader(
            classLoader = ClasspathTypeLookup::class.java.classLoader,
            jreOnly = false,
        )

        assertTrue(lookup.exists("java.lang.String"))
        assertTrue(lookup.exists(ClasspathTypeLookup::class.java.name))
        assertFalse(lookup.exists("com.example.MissingType"))
    }

    @Test
    fun `fromClassLoader caches both hits and misses`() {
        val loads = ConcurrentHashMap<String, AtomicInteger>()
        val loader = object : ClassLoader(ClasspathTypeLookup::class.java.classLoader) {
            override fun loadClass(name: String): Class<*> {
                loads.computeIfAbsent(name) { AtomicInteger(0) }.incrementAndGet()
                return when (name) {
                    "com.example.Present" -> String::class.java
                    "com.example.Broken" -> throw NoClassDefFoundError("missing dependency")
                    else -> throw ClassNotFoundException(name)
                }
            }
        }
        val lookup = ClasspathTypeLookup.fromClassLoader(loader, jreOnly = false)

        assertTrue(lookup.exists("com.example.Present"))
        assertTrue(lookup.exists("com.example.Present"))
        assertFalse(lookup.exists("com.example.Missing"))
        assertFalse(lookup.exists("com.example.Missing"))
        assertFalse(lookup.exists("com.example.Broken"))
        assertFalse(lookup.exists("com.example.Broken"))

        assertEquals(1, loads["com.example.Present"]?.get())
        assertEquals(1, loads["com.example.Missing"]?.get())
        assertEquals(1, loads["com.example.Broken"]?.get())
    }

    @Test
    fun `fromClassLoader evicts least recently used entries when maxCacheSize is exceeded`() {
        val loads = ConcurrentHashMap<String, AtomicInteger>()
        val loader = object : ClassLoader(null) {
            override fun loadClass(name: String): Class<*> {
                loads.computeIfAbsent(name) { AtomicInteger(0) }.incrementAndGet()
                return String::class.java
            }
        }
        val lookup = ClasspathTypeLookup.fromClassLoader(loader, jreOnly = false, maxCacheSize = 2)

        assertTrue(lookup.exists("com.example.A"))
        assertTrue(lookup.exists("com.example.B"))
        // Touch A so B becomes least recently used.
        assertTrue(lookup.exists("com.example.A"))
        assertTrue(lookup.exists("com.example.C"))

        // A stays cached; B was evicted and reloads on next probe.
        assertTrue(lookup.exists("com.example.A"))
        assertTrue(lookup.exists("com.example.B"))

        assertEquals(1, loads["com.example.A"]?.get())
        assertEquals(2, loads["com.example.B"]?.get())
        assertEquals(1, loads["com.example.C"]?.get())
    }

    @Test
    fun `fromClassLoader rejects non-positive maxCacheSize`() {
        val loader = ClasspathTypeLookup::class.java.classLoader
        assertThrows<IllegalArgumentException> {
            ClasspathTypeLookup.fromClassLoader(loader, maxCacheSize = 0)
        }
        assertThrows<IllegalArgumentException> {
            ClasspathTypeLookup.fromClassLoader(loader, maxCacheSize = -1)
        }
    }
}
