// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.groovylsp.bsp.resolver

import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CachedResolverTest {

    @Test
    fun `both classpaths share a versioned snapshot until invalidated`() {
        val delegate = TestResolver()
        val resolver = CachedResolver(delegate)

        assertEquals(delegate.entries(1), resolver.classpath)
        assertEquals(delegate.scripts(1), resolver.buildScriptClasspath)
        assertEquals(1, delegate.classpathReads)
        assertEquals(1, delegate.scriptReads)

        delegate.currentBuildFileVersion = 2
        assertEquals(delegate.scripts(2), resolver.buildScriptClasspath)
        assertEquals(delegate.entries(2), resolver.classpath)
        assertEquals(2, delegate.classpathReads)
        assertEquals(2, delegate.scriptReads)

        resolver.clearCache()
        assertEquals(delegate.entries(2), resolver.classpath)
        assertEquals(3, delegate.classpathReads)
        assertEquals(3, delegate.scriptReads)
    }

    @Test
    fun `unknown version continues to refresh`() {
        val delegate = TestResolver().apply { currentBuildFileVersion = -1 }
        val resolver = CachedResolver(delegate)

        assertEquals(delegate.entries(-1), resolver.classpath)
        assertEquals(delegate.scripts(-1), resolver.buildScriptClasspath)
        assertEquals(2, delegate.classpathReads)
        assertEquals(2, delegate.scriptReads)
    }

    @Test
    fun `failed refresh retains the previous complete snapshot`() {
        val delegate = TestResolver()
        val resolver = CachedResolver(delegate)
        assertEquals(delegate.entries(1), resolver.classpath)

        delegate.currentBuildFileVersion = 2
        delegate.beforeScriptRead = { error("script resolution failed") }
        assertFailsWith<IllegalStateException> { resolver.classpath }

        // A delegate can return an earlier version after the build file is restored.
        delegate.currentBuildFileVersion = 1
        delegate.beforeScriptRead = {}
        assertEquals(delegate.entries(1), resolver.classpath)
        assertEquals(delegate.scripts(1), resolver.buildScriptClasspath)
    }

    @Test
    fun `clearing during a classpath refresh leaves the in-flight result available`() {
        assertConcurrentClear({ it.classpath }, { it.entries(1) })
    }

    @Test
    fun `clearing during a build script refresh leaves the in-flight result available`() {
        assertConcurrentClear({ it.buildScriptClasspath }, { it.scripts(1) })
    }

    private fun <T> assertConcurrentClear(read: (CachedResolver) -> T, expected: (TestResolver) -> T) {
        val refreshing = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val delegate = TestResolver().apply {
            beforeScriptRead = {
                refreshing.countDown()
                assertTrue(releaseRefresh.await(5, TimeUnit.SECONDS), "refresh was never released")
            }
        }
        val resolver = CachedResolver(delegate)
        val lookup = FutureTask { read(resolver) }
        val clear = FutureTask { resolver.clearCache() }
        val reader = thread(start = false, isDaemon = true) { lookup.run() }
        val clearer = thread(start = false, isDaemon = true) { clear.run() }

        try {
            reader.start()
            assertTrue(refreshing.await(5, TimeUnit.SECONDS), "delegate did not begin refreshing")
            clearer.start()
            // The refresh holds the write lock; wait until the competing clear is queued.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (clearer.state != Thread.State.WAITING && System.nanoTime() < deadline) {
                TimeUnit.MILLISECONDS.sleep(1)
            }
            assertEquals(Thread.State.WAITING, clearer.state)
            releaseRefresh.countDown()

            assertEquals(expected(delegate), lookup.get(5, TimeUnit.SECONDS))
            clear.get(5, TimeUnit.SECONDS)
            assertEquals(expected(delegate), read(resolver))
            assertEquals(2, delegate.classpathReads)
            assertEquals(2, delegate.scriptReads)
        } finally {
            releaseRefresh.countDown()
            reader.join(TimeUnit.SECONDS.toMillis(5))
            clearer.join(TimeUnit.SECONDS.toMillis(5))
        }
    }

    private class TestResolver : ClassPathResolver {
        override var currentBuildFileVersion: Long = 1
        var beforeScriptRead: () -> Unit = {}
        var classpathReads = 0
        var scriptReads = 0

        override val classpath: Set<ClassPathEntry>
            get() {
                classpathReads++
                return entries(currentBuildFileVersion)
            }

        override val buildScriptClasspath: Set<Path>
            get() {
                scriptReads++
                beforeScriptRead()
                return scripts(currentBuildFileVersion)
            }

        fun entries(version: Long): Set<ClassPathEntry> = setOf(ClassPathEntry(Path.of("classpath-$version.jar")))

        fun scripts(version: Long): Set<Path> = setOf(Path.of("script-$version.jar"))
    }
}
