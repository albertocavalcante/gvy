// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RulesetFileCacheTest {

    @TempDir
    lateinit var cacheDir: Path

    @Test
    fun `same ruleset content reuses cached file path`() {
        val cache = RulesetFileCache(cacheDir)

        val rulesetContent = "ruleset { TrailingWhitespace }"
        val first = cache.getOrCreate(rulesetContent)
        val second = cache.getOrCreate(rulesetContent)

        assertEquals(first, second)
        assertTrue(Files.exists(first))
    }

    @Test
    fun `different ruleset content uses different cached file paths`() {
        val cache = RulesetFileCache(cacheDir)

        val first = cache.getOrCreate("ruleset { TrailingWhitespace }")
        val second = cache.getOrCreate("ruleset { EmptyClass }")

        assertNotEquals(first, second)
        assertTrue(Files.exists(first))
        assertTrue(Files.exists(second))
    }

    @Test
    fun `cached ruleset file contains the original content`() {
        val cache = RulesetFileCache(cacheDir)

        val rulesetContent = "ruleset { TrailingWhitespace }"
        val path = cache.getOrCreate(rulesetContent)

        val stored = Files.readString(path)
        assertNotNull(stored)
        assertEquals(rulesetContent, stored)
    }

    @Test
    fun `concurrent caches handle file creation races`() {
        val cache1 = RulesetFileCache(cacheDir)
        val cache2 = RulesetFileCache(cacheDir)

        val rulesetContent = "ruleset { TrailingWhitespace }"

        val barrier = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(
                executor.submit<Path> {
                    barrier.await(5, TimeUnit.SECONDS)
                    cache1.getOrCreate(rulesetContent)
                },
                executor.submit<Path> {
                    barrier.await(5, TimeUnit.SECONDS)
                    cache2.getOrCreate(rulesetContent)
                },
            )

            val first = futures[0].get(10, TimeUnit.SECONDS)
            val second = futures[1].get(10, TimeUnit.SECONDS)

            assertEquals(first, second)
            assertTrue(Files.exists(first))

            Files.newDirectoryStream(cacheDir).use { entries ->
                for (entry in entries) {
                    assertTrue(!entry.fileName.toString().endsWith(".tmp"), "No temp files should remain")
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `evicts oldest unleased ruleset file when capacity is exceeded`() {
        val cache = RulesetFileCache(cacheDir, maxEntries = 2)

        val first = cache.getOrCreate("ruleset { TrailingWhitespace }")
        val second = cache.getOrCreate("ruleset { EmptyClass }")
        val third = cache.getOrCreate("ruleset { UnusedImport }")

        assertFalse(Files.exists(first), "Least-recently-used unleased ruleset should be evicted and deleted")
        assertTrue(Files.exists(second))
        assertTrue(Files.exists(third))

        // Re-requesting an evicted ruleset recreates it cleanly on disk.
        val recreated = cache.getOrCreate("ruleset { TrailingWhitespace }")
        assertEquals(first, recreated)
        assertTrue(Files.exists(recreated))
    }

    @Test
    fun `defers deleting evicted ruleset file while a lease is still active`() {
        val cache = RulesetFileCache(cacheDir, maxEntries = 1)

        val firstLease = cache.acquire("ruleset { TrailingWhitespace }")
        try {
            val secondLease = cache.acquire("ruleset { EmptyClass }")
            try {
                assertTrue(Files.exists(firstLease.path), "Evicted file must stay readable while lease is held")
                assertTrue(Files.exists(secondLease.path))
            } finally {
                secondLease.close()
            }
            assertTrue(Files.exists(firstLease.path), "Evicted file must remain until its own lease closes")
        } finally {
            firstLease.close()
        }

        assertFalse(Files.exists(firstLease.path), "Evicted file should be deleted once its last lease closes")
    }

    @Test
    fun `re-acquiring an evicted leased ruleset cancels pending deletion`() {
        val cache = RulesetFileCache(cacheDir, maxEntries = 1)
        val firstContent = "ruleset { TrailingWhitespace }"

        val leaseA = cache.acquire(firstContent)
        val evictedPath = leaseA.path
        // Evict firstContent while leaseA is still active (marks evictedPath pendingDeletion).
        cache.acquire("ruleset { EmptyClass }").close()
        // Re-acquire firstContent before leaseA closes; it becomes live in the cache again.
        val leaseB = cache.acquire(firstContent)
        leaseA.close()
        leaseB.close()

        assertTrue(Files.exists(evictedPath), "Re-cached ruleset file must not be deleted when prior leases close")
    }
}
