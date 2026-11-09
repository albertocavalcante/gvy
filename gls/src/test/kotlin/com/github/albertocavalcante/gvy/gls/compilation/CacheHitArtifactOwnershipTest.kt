package com.github.albertocavalcante.gvy.gls.compilation

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CacheHitArtifactOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `a cache hit invalidated after lookup cannot restore retired index facts`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.service.compile(fixture.uri, fixture.content)
        val cached = assertNotNull(fixture.service.getParseResult(fixture.uri))
        val cache = fixture.service.compilationCacheService
        var reads = 0
        try {
            mockkObject(cache)
            every { cache.getCachedSnapshot(fixture.uri, fixture.content, any()) } answers {
                val actual: CachedCompilation? = callOriginal()
                assertSame(cached, actual?.parseResult)
                reads++
                // The real lookup has released its LRU monitor before invalidation enters.
                fixture.service.invalidateCache(fixture.uri)
                actual
            }

            fixture.finishRetired { fixture.service.compile(fixture.uri, fixture.content) }

            assertEquals(1, reads)
            fixture.assertEmpty()
        } finally {
            unmockkObject(cache)
        }
        fixture.service.compile(fixture.uri, fixture.content)
        fixture.assertPublished(fixture.content)
        assertEquals(2, fixture.requests.size)
    }

    @Test
    fun `an old cache hit cannot overwrite a reopened buffer's derived facts`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.documents.put(fixture.uri, fixture.content, 1)
        fixture.service.compile(fixture.uri, fixture.content)
        val cached = assertNotNull(fixture.service.getParseResult(fixture.uri))
        val cache = fixture.service.compilationCacheService
        val newer = "class Example { String currentMember }"
        var reads = 0
        var newerPublication: Deferred<CompilationResult>? = null
        var expected: ArtifactOwnershipFixture.PublishedArtifacts? = null
        try {
            mockkObject(cache)
            every { cache.getCachedSnapshot(fixture.uri, fixture.content, any()) } answers {
                val actual: CachedCompilation? = callOriginal()
                assertSame(cached, actual?.parseResult)
                reads++
                fixture.documents.remove(fixture.uri)
                fixture.documents.put(fixture.uri, newer, 1)
                newerPublication = async(start = CoroutineStart.UNDISPATCHED) {
                    fixture.service.compile(fixture.uri, newer)
                }
                assertTrue(assertNotNull(newerPublication).isCompleted)
                expected = fixture.assertPublished(newer, "currentMember")
                actual
            }

            fixture.finishRetired { fixture.service.compile(fixture.uri, fixture.content) }

            assertEquals(1, reads)
            assertNotNull(newerPublication).await()
            fixture.assertSamePublication(assertNotNull(expected))
            fixture.assertPublished(newer, "currentMember")
        } finally {
            unmockkObject(cache)
        }
    }
}
