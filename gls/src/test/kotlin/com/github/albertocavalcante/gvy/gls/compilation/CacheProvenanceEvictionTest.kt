package com.github.albertocavalcante.gvy.gls.compilation

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CacheProvenanceEvictionTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `eviction cannot discard the provenance of a held parse from an older compiler context`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val dependency = directory.resolve("src/Other.groovy").toUri()
        val before = "class Other { String before }"
        val after = "class Other { String after }"
        fixture.documents.put(dependency, before, 1)
        fixture.service.compile(fixture.uri, fixture.content)
        val original = fixture.assertPublished(fixture.content)
        fixture.documents.update(dependency, after, 2)
        val cache = fixture.service.compilationCacheService
        val fingerprint = fixture.service.workspaceManager.getConfigurationFingerprint()
        val once = AtomicBoolean()
        val hits = AtomicInteger()
        var replacement: Deferred<CompilationResult>? = null
        try {
            mockkObject(cache)
            every { cache.getCachedSnapshot(fixture.uri, fixture.content, fingerprint) } answers {
                val held: CachedCompilation = assertNotNull(callOriginal())
                if (once.compareAndSet(false, true)) {
                    hits.incrementAndGet()
                    assertSame(original.parsed, held.parseResult)
                    replacement = async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.service.compile(dependency, after)
                    }
                    assertTrue(assertNotNull(replacement).isCompleted)
                    // Only Other is open. A real cap reduction evicts the closed target entry and its receipt.
                    cache.resize(1)
                    assertNull(cache.getCached(fixture.uri), "The held entry must really be evicted")
                    cache.resize(2) // Leave room for the target's eventual current-context publication.
                }
                held
            }

            val result = fixture.service.compile(fixture.uri, fixture.content)

            assertTrue(result.isSuccess)
            assertEquals(1, hits.get())
            assertTrue(assertNotNull(replacement).await().isSuccess)
            val current = fixture.assertPublished(fixture.content)
            assertNotSame(original.parsed, current.parsed, "Lost receipt metadata cannot authorize old compiler inputs")
            assertEquals(2, fixture.requests.count { it.uri == fixture.uri })
            assertEquals(after, fixture.requests.last { it.uri == fixture.uri }.openSources[dependency])
        } finally {
            try {
                replacement?.cancel()
                withContext(NonCancellable) { replacement?.join() }
            } finally {
                unmockkObject(cache)
                fixture.service.clearCaches()
            }
        }
    }
}
