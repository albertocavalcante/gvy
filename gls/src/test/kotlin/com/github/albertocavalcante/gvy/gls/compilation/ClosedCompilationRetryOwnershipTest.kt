package com.github.albertocavalcante.gvy.gls.compilation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ClosedCompilationRetryOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `an active closed-file waiter publishes after its shared owner is cancelled`(): Unit = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = ArtifactOwnershipFixture(directory, dispatcher)
        assertNull(fixture.documents.getSnapshot(fixture.uri), "Exercise the closed-file source observation")
        val ownerJob = SupervisorJob()
        val owner = CoroutineScope(ownerJob + dispatcher)
        val created = fixture.service.compileAsync(owner, fixture.uri, fixture.content)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            val result = assertNotNull(fixture.service.ensureCompiled(fixture.uri))
            currentCoroutineContext().ensureActive()
            result
        }
        try {
            assertFalse(waiter.isCompleted)
            assertSame(created, fixture.service.compilationCacheService.getActiveCompilation(fixture.uri))
            assertTrue(fixture.requests.isEmpty(), "The waiter must adopt the queued creator before any real parse")

            ownerJob.cancel()
            val result = waiter.await()

            currentCoroutineContext().ensureActive()
            assertTrue(created.isCancelled)
            assertTrue(result.isSuccess)
            assertEquals(fixture.content, result.sourceText)
            fixture.assertPublished(fixture.content)
            assertEquals(1, fixture.requests.size, "Only the active waiter's replacement should reach the real parser")
            assertNull(fixture.service.compilationCacheService.getActiveCompilation(fixture.uri))
            assertEquals(0, fixture.service.getCacheStatistics()["activeCompilations"])
        } finally {
            ownerJob.cancel()
            waiter.cancel()
            withContext(NonCancellable) {
                waiter.join()
                ownerJob.join()
            }
            fixture.service.clearCaches()
        }
    }
}
