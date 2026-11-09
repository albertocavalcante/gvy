package com.github.albertocavalcante.gvy.gls.compilation

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueuedCompilerContextOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `same text dependency edit does not share an owner that can no longer publish`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val dependency = directory.resolve("Dependency.groovy").toUri()
        val dependencySource = "class Dependency {}"
        fixture.documents.put(dependency, dependencySource, 1)
        val retired = fixture.service.compileAsync(this, fixture.uri, fixture.content)
        assertNotNull(fixture.documents.update(dependency, dependencySource, 2))

        val current = fixture.service.compileAsync(this, fixture.uri, fixture.content)

        assertTrue(retired !== current, "The earlier editor revision has no publication authority")
        fixture.finishRetired { retired.await() }
        assertTrue(current.await().isSuccess)
        fixture.assertPublished(fixture.content)
    }

    @Test
    fun `changed open dependency sources cannot share the same target document job`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val dependency = directory.resolve("src/Other.groovy").toUri()
        val before = "class Other { String before }"
        val after = "class Other { String after }"
        fixture.documents.put(fixture.uri, fixture.content, 1)
        fixture.documents.put(dependency, before, 1)
        val old = fixture.service.compileAsync(this, fixture.uri, fixture.content)
        fixture.documents.update(dependency, after, 2)

        val current = fixture.service.compileAsync(this, fixture.uri, fixture.content)

        assertNotSame(old, current, "Unchanged target text does not make different compiler openSources compatible")
        fixture.finishRetired { old.await() }
        if (fixture.requests.isEmpty()) {
            assertTrue(old.isCancelled)
        } else {
            assertEquals(before, fixture.requests.first().openSources[dependency])
        }
        assertEquals(fixture.content, current.await().sourceText)
        assertEquals(after, fixture.requests.last().openSources[dependency])
        fixture.assertPublished(fixture.content)
    }

    @Test
    fun `queued work cannot publish after its compiler context changes before dispatch`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.updateContext("v1")
        val capturedClasspath = fixture.service.workspaceManager.getDependencyClasspath()
        val capturedRoots = fixture.service.workspaceManager.getSourceRoots()
        val queued = fixture.service.compileAsync(this, fixture.uri, fixture.content)
        fixture.updateContext("v2")

        fixture.finishRetired { queued.await() }

        val parsed = fixture.requests.firstOrNull()
        if (parsed == null) {
            assertTrue(queued.isCancelled, "Skipping the captured context requires explicit retirement")
        } else {
            assertEquals(capturedClasspath, parsed.classpath, "Old work cannot borrow a newer classpath")
            assertEquals(capturedRoots, parsed.sourceRoots, "Old work cannot borrow newer source roots")
        }
        fixture.assertEmpty()
        fixture.service.compile(fixture.uri, fixture.content)
        fixture.assertPublished(fixture.content)
        val fingerprint = fixture.service.workspaceManager.getConfigurationFingerprint()
        assertNotNull(fixture.service.compilationCacheService.getCached(fixture.uri, fixture.content, fingerprint))
    }

    @Test
    fun `returning to a queued fingerprint cannot share a parse with incompatible actual inputs`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        fixture.updateContext("v1")
        val workspace = fixture.service.workspaceManager
        val queuedFingerprint = workspace.getConfigurationFingerprint()
        val queuedClasspath = workspace.getDependencyClasspath()
        val queued = fixture.service.compileAsync(this, fixture.uri, fixture.content)
        val incompatible = Files.createDirectories(directory.resolve("incompatible-dependencies"))
        workspace.updateDependencies(listOf(incompatible))
        var acquired: Deferred<CompilationResult>? = null
        fun acquireCurrent() {
            workspace.updateDependencies(queuedClasspath)
            assertEquals(queuedFingerprint, workspace.getConfigurationFingerprint())
            acquired = fixture.service.compileAsync(this, fixture.uri, fixture.content)
        }
        fixture.afterParse = { _, _ ->
            // Model a caller interleaving with workspace mutation before the facade's later clear.
            acquireCurrent()
        }

        fixture.finishRetired { queued.await() }

        val retiredRequest = fixture.requests.firstOrNull()
        if (fixture.parseHookHits == 0) {
            // Validation may retire the queued generation before invoking the parser at all.
            assertTrue(queued.isCancelled)
            assertNull(retiredRequest)
            fixture.assertEmpty()
            fixture.afterParse = null
            acquireCurrent()
        } else {
            assertEquals(1, fixture.parseHookHits)
            assertNotNull(retiredRequest)
        }
        val current = assertNotNull(acquired)
        assertTrue(
            retiredRequest == null || retiredRequest.classpath == queuedClasspath || current !== queued,
            "A matching queued fingerprint must not adopt work that actually parsed another classpath",
        )
        current.await()
        assertEquals(queuedClasspath, fixture.requests.last().classpath)
        fixture.assertPublished(fixture.content)
        assertNotNull(
            fixture.service.compilationCacheService.getCached(fixture.uri, fixture.content, queuedFingerprint),
        )
    }
}
