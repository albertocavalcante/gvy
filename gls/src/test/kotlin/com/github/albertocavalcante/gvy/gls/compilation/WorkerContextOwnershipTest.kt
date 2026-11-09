package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.worker.defaultWorkerDescriptors
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkerContextOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `switching worker after parsing retires all old artifacts on unchanged source`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val oldSession = fixture.selectedWorkerSession()
        val replacement = defaultWorkerDescriptors().first().copy(id = "replacement-worker")
        fixture.afterParse = { _, _ ->
            assertTrue(fixture.service.updateSelectedWorker(replacement))
            fixture.observeCurrentWorker()
        }

        fixture.finishRetired { fixture.service.compile(fixture.uri, fixture.content) }

        assertEquals(1, fixture.parseHookHits)
        assertSame(oldSession, assertNotNull(fixture.workerObservations.firstOrNull()).session)
        fixture.assertEmpty()
        val currentSession = fixture.selectedWorkerSession()
        assertNotSame(oldSession, currentSession)
        fixture.service.compile(fixture.uri, fixture.content)
        assertSame(currentSession, fixture.workerObservations.last().session)
        fixture.assertPublished(fixture.content)
        assertEquals(replacement.id, fixture.service.getSelectedWorker()?.id)
    }

    @Test
    fun `queued work must retain its worker or retire before another worker parses it`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val capturedSession = fixture.selectedWorkerSession()
        val queued = fixture.service.compileAsync(this, fixture.uri, fixture.content)
        val replacement = defaultWorkerDescriptors().first().copy(id = "replacement-worker")
        assertTrue(fixture.service.updateSelectedWorker(replacement))
        fixture.observeCurrentWorker()
        val currentSession = fixture.selectedWorkerSession()
        assertNotSame(capturedSession, currentSession)

        fixture.finishRetired { queued.await() }

        val oldParse = fixture.workerObservations.firstOrNull()
        if (oldParse == null) {
            assertTrue(queued.isCancelled)
        } else {
            assertSame(capturedSession, oldParse.session, "A queued request cannot borrow the newer selected worker")
        }
        fixture.assertEmpty()
        fixture.service.compile(fixture.uri, fixture.content)
        assertSame(currentSession, fixture.workerObservations.last().session)
        fixture.assertPublished(fixture.content)
    }
}
