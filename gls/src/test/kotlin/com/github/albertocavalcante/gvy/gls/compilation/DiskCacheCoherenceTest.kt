package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.nativeapi.ParseResult
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DiskCacheCoherenceTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `closed compilation follows newly indexed disk text instead of the old cached parse`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        try {
            assertNull(fixture.documents.getSnapshot(fixture.uri), "This is a closed disk source")
            assertTrue(fixture.service.compile(fixture.uri, fixture.content).isSuccess)
            val original = fixture.assertPublished(fixture.content)
            Files.writeString(fixture.path, CURRENT)

            val indexed = assertNotNull(fixture.service.symbolIndexingService.indexFile(fixture.uri))
            assertNotSame(original.symbols, indexed)
            val indexedNames = indexed.getSymbols(fixture.uri).map { it.name }
            assertContains(indexedNames, "currentMember", "The real disk indexer must observe the replacement source")
            assertFalse("oldMember" in indexedNames)

            val result = assertNotNull(fixture.service.ensureCompiled(fixture.uri))

            assertTrue(result.isSuccess)
            assertEquals(CURRENT, result.sourceText)
            val current = fixture.assertPublished(CURRENT, "currentMember")
            assertNotSame(original.parsed, current.parsed)
            assertNull(fixture.documents.getSnapshot(fixture.uri), "No editor buffer supplied the new text")
        } finally {
            fixture.service.clearCaches()
        }
    }

    @Test
    fun `a held closed cache lookup cannot overwrite a newer full disk publication`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val cache = fixture.service.compilationCacheService
        try {
            assertNull(fixture.documents.getSnapshot(fixture.uri), "This is a closed disk source")
            assertTrue(fixture.service.compile(fixture.uri, fixture.content).isSuccess)
            val original = fixture.assertPublished(fixture.content)
            var reads = 0
            var armed = true
            var replacement: Deferred<CompilationResult>? = null
            var expected: ArtifactOwnershipFixture.PublishedArtifacts? = null
            try {
                mockkObject(cache)
                every { cache.getCached(fixture.uri, fixture.content, any()) } answers {
                    val held: ParseResult? = callOriginal()
                    if (armed) {
                        armed = false
                        reads++
                        assertSame(original.parsed, held, "The held value must come from the actual shared cache")
                        Files.writeString(fixture.path, CURRENT)
                        replacement = async(start = CoroutineStart.UNDISPATCHED) {
                            fixture.service.compile(fixture.uri, CURRENT)
                        }
                        assertTrue(assertNotNull(replacement).isCompleted, "The real replacement must publish first")
                        expected = fixture.assertPublished(CURRENT, "currentMember")
                    }
                    held
                }

                try {
                    fixture.service.ensureCompiled(fixture.uri)
                } catch (_: CancellationException) {
                    // Retiring the old acquisition may cancel it; cancellation of this test still propagates.
                    currentCoroutineContext().ensureActive()
                }

                assertEquals(1, reads, "The old lookup must be held across the real replacement publication")
                assertTrue(assertNotNull(replacement).await().isSuccess)
                fixture.assertSamePublication(assertNotNull(expected))
                fixture.assertPublished(CURRENT, "currentMember")
                assertNull(fixture.documents.getSnapshot(fixture.uri))
            } finally {
                try {
                    replacement?.cancel()
                    withContext(NonCancellable) { replacement?.join() }
                } finally {
                    unmockkObject(cache)
                }
            }
        } finally {
            fixture.service.clearCaches()
        }
    }

    private companion object {
        const val CURRENT = "class Example { String currentMember }"
    }
}
