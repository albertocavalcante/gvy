package com.github.albertocavalcante.gvy.gls.compilation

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

class CompilationArtifactOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `an unchanged observed snapshot cannot authorize different requested source`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val currentSource = "class Example { String currentMember }"
        fixture.documents.put(fixture.uri, currentSource, 2)
        val currentSnapshot = assertNotNull(fixture.documents.getSnapshot(fixture.uri))
        fixture.service.compile(fixture.uri, currentSource)
        val expected = fixture.assertPublished(currentSource, "currentMember")

        val stale = fixture.service.compileAsync(this, fixture.uri, fixture.content)
        fixture.finishRetired { stale.await() }

        assertSame(currentSnapshot, fixture.documents.getSnapshot(fixture.uri))
        fixture.assertSamePublication(expected)
        fixture.assertPublished(currentSource, "currentMember")
    }

    @Test
    fun `URI invalidation rejects all old artifacts and permits current recovery`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.afterParse = { _, _ -> fixture.service.invalidateCache(fixture.uri) }

        fixture.finishRetired { fixture.service.compile(fixture.uri, fixture.content) }

        assertEquals(1, fixture.parseHookHits)
        fixture.assertEmpty()
        fixture.service.compile(fixture.uri, fixture.content)
        fixture.assertPublished(fixture.content)
        assertEquals(2, fixture.requests.size)
    }

    @Test
    fun `global clear rejects all old artifacts and permits current recovery`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.afterParse = { _, _ -> fixture.service.clearCaches() }

        fixture.finishRetired { fixture.service.compile(fixture.uri, fixture.content) }

        assertEquals(1, fixture.parseHookHits)
        fixture.assertEmpty()
        fixture.service.compile(fixture.uri, fixture.content)
        fixture.assertPublished(fixture.content)
    }

    @Test
    fun `changed compiler context rejects old facts even when source is unchanged`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.updateContext("v1")
        val retiredFingerprint = fixture.service.workspaceManager.getConfigurationFingerprint()
        fixture.afterParse = { _, _ -> fixture.updateContext("v2") }

        fixture.finishRetired { fixture.service.compile(fixture.uri, fixture.content) }

        assertEquals(1, fixture.parseHookHits)
        fixture.assertEmpty()
        fixture.service.compile(fixture.uri, fixture.content)
        fixture.assertPublished(fixture.content)
        val currentFingerprint = fixture.service.workspaceManager.getConfigurationFingerprint()
        assertTrue(retiredFingerprint != currentFingerprint)
        assertNotNull(fixture.service.compilationCacheService.getCached(fixture.uri, fixture.content, currentFingerprint))
    }

    @Test
    fun `an old parse cannot overwrite a newer complete publication`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val newer = "class Example { String currentMember }"
        var newerPublication: Deferred<CompilationResult>? = null
        var expected: ArtifactOwnershipFixture.PublishedArtifacts? = null
        fixture.afterParse = { _, _ ->
            newerPublication = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.service.compile(fixture.uri, newer)
            }
            assertTrue(assertNotNull(newerPublication).isCompleted)
            expected = fixture.assertPublished(newer, "currentMember")
        }

        fixture.finishRetired { fixture.service.compile(fixture.uri, fixture.content) }

        assertEquals(1, fixture.parseHookHits)
        assertNotNull(newerPublication).await()
        fixture.assertSamePublication(assertNotNull(expected))
        fixture.assertPublished(newer, "currentMember")
        assertEquals(2, fixture.requests.size)
    }

    @Test
    fun `an invalidated old parse cannot replace a recovered publication`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val newer = "class Example { String recoveredMember }"
        var newerPublication: Deferred<CompilationResult>? = null
        var expected: ArtifactOwnershipFixture.PublishedArtifacts? = null
        fixture.afterParse = { _, _ ->
            fixture.service.invalidateCache(fixture.uri)
            newerPublication = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.service.compile(fixture.uri, newer)
            }
            assertTrue(assertNotNull(newerPublication).isCompleted)
            expected = fixture.assertPublished(newer, "recoveredMember")
        }

        fixture.finishRetired { fixture.service.compile(fixture.uri, fixture.content) }

        assertEquals(1, fixture.parseHookHits)
        assertNotNull(newerPublication).await()
        fixture.assertSamePublication(assertNotNull(expected))
        fixture.assertPublished(newer, "recoveredMember")
    }
}
