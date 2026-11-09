package com.github.albertocavalcante.gvy.gls.compilation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** Fence the existing legacy recovery writer until #1188 can remove it after disk freshness is coherent. */
class AccessorArtifactOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `accessor cached recovery cannot lose provenance across an editor input change`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.seedRealScript()
        Files.writeString(fixture.path, fixture.content)
        val recovered = assertNotNull(fixture.service.getValidParseResult(fixture.uri))
        assertEquals(Phases.CONVERSION, recovered.outcome.achievedPhase)
        assertTrue(!fixture.service.parseResultAccessor.isSuspiciousScript(fixture.uri, recovered))
        val previousRequests = fixture.requests.size
        fixture.documents.put(directory.resolve("Dependency.groovy").toUri(), "class Dependency {}", 1)

        assertTrue(fixture.service.compile(fixture.uri, fixture.content).isSuccess)

        assertTrue(fixture.requests.size > previousRequests, "A different editor context must acquire fresh work")
        assertNotSame(recovered, fixture.service.getParseResult(fixture.uri))
        assertEquals(Phases.CANONICALIZATION, fixture.service.getParseResult(fixture.uri)?.outcome?.achievedPhase)
        fixture.assertPublished(fixture.content)
    }

    @Test
    fun `accessor recovery cannot restore artifacts invalidated during its conversion parse`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.seedRealScript()
        fixture.afterParse = { request, _ ->
            assertEquals(Phases.CONVERSION, request.compilePhase)
            fixture.service.invalidateCache(fixture.uri)
        }

        fixture.finishRetiredAccessor()

        assertEquals(1, fixture.parseHookHits)
        fixture.assertEmpty()
        fixture.service.compile(fixture.uri, fixture.content)
        fixture.assertPublished(fixture.content)
    }

    @Test
    fun `accessor recovery cannot label retired source with a newer configuration and replace B`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.updateContext("v1")
        fixture.seedRealScript()
        val newer = "class Example { String currentMember }"
        var newerPublication: Deferred<CompilationResult>? = null
        var expected: ArtifactOwnershipFixture.PublishedArtifacts? = null
        fixture.afterParse = { request, _ ->
            assertEquals(Phases.CONVERSION, request.compilePhase)
            fixture.updateContext("v2")
            newerPublication = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.service.compile(fixture.uri, newer)
            }
            assertTrue(assertNotNull(newerPublication).isCompleted)
            expected = fixture.assertPublished(newer, "currentMember")
        }

        fixture.finishRetiredAccessor()

        assertEquals(1, fixture.parseHookHits)
        assertNotNull(newerPublication).await()
        fixture.assertSamePublication(assertNotNull(expected))
        fixture.assertPublished(newer, "currentMember")
        val fingerprint = fixture.service.workspaceManager.getConfigurationFingerprint()
        assertNotNull(fixture.service.compilationCacheService.getCached(fixture.uri, newer, fingerprint))
    }

    private suspend fun ArtifactOwnershipFixture.seedRealScript() {
        val source = "println 'healthy script'"
        Files.writeString(path, source)
        assertTrue(service.compile(uri, source).isSuccess)
        val parsed = assertNotNull(service.getParseResult(uri))
        assertEquals(Phases.CANONICALIZATION, parsed.outcome.achievedPhase)
        assertTrue(service.parseResultAccessor.isSuspiciousScript(uri, parsed), "Use a real eligible legacy writer")
    }

    private suspend fun ArtifactOwnershipFixture.finishRetiredAccessor() {
        try {
            service.getValidParseResult(uri)?.let { assertNotNull(it.ast) }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
        }
    }
}
