package com.github.albertocavalcante.gvy.gls.compilation

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueuedWorkspaceOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `workspace work queued before clear cannot republish after the clear`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val compiler = fixture.service.getWorkspaceCompiler()
        val dispatcher = HoldingDispatcher(StandardTestDispatcher(testScheduler))
        val batch = async { compiler.compileWorkspace(dispatcher) }
        try {
            dispatcher.queued.await()
            assertTrue(fixture.requests.isEmpty(), "The real parser must not have started")
            fixture.service.clearCaches()

            dispatcher.releaseAll()
            batch.await()

            fixture.assertEmpty()
            assertNull(compiler.getResolvedModule(fixture.uri), "An old queued batch must not restore a cleared module")
            assertTrue(compiler.compileWorkspace().success, "The current generation must still compile")
            assertNotNull(compiler.getResolvedModule(fixture.uri))
        } finally {
            batch.cancel()
            dispatcher.releaseAll()
            batch.join()
        }
    }

    @Test
    fun `cancelling never-entered workspace children releases their prepared publications`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val compiler = fixture.service.getWorkspaceCompiler()
        val semantic = readField<SemanticIndexer>(fixture.service, "semanticIndexer")
        val guard = fixture.service.compilationCacheService.publicationGuard
        val semanticTokens = ConcurrentLinkedQueue<SemanticIndexer.Publication>()
        val artifactTokens = ConcurrentLinkedQueue<ArtifactPublicationGuard.Publication>()
        val dispatcher = HoldingDispatcher(StandardTestDispatcher(testScheduler))
        var batch: Deferred<WorkspaceCompilationResult>? = null
        try {
            mockkObject(semantic, guard)
            every { semantic.begin(fixture.uri) } answers { callOriginal().also { semanticTokens += it } }
            every { guard.capture(fixture.uri) } answers { callOriginal().also { artifactTokens += it } }
            val activeBatch = async { compiler.compileWorkspace(dispatcher) }
            batch = activeBatch
            dispatcher.queued.await()
            assertEquals(1, semanticTokens.size, "Capture semantic ownership before exposing the child")
            assertEquals(1, artifactTokens.size, "Capture artifact ownership before exposing the child")

            activeBatch.cancel()
            dispatcher.releaseAll()
            activeBatch.join()

            assertTrue(fixture.requests.isEmpty(), "Cancellation must happen before the real worker is entered")
            assertTrue(semanticTokens.all { it.isClosed })
            assertTrue(artifactTokens.all { it.isClosed })
            fixture.assertEmpty()
        } finally {
            try {
                batch?.cancel()
                dispatcher.releaseAll()
                withContext(NonCancellable) { batch?.join() }
            } finally {
                unmockkObject(semantic, guard)
            }
        }
    }

    private class HoldingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        val queued = CompletableDeferred<Unit>()
        private val pending = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pending += context to block
            queued.complete(Unit)
        }

        fun releaseAll() {
            while (true) {
                val next = pending.poll() ?: return
                delegate.dispatch(next.first, next.second)
            }
        }
    }

    private companion object {
        inline fun <reified T : Any> readField(owner: Any, name: String): T =
            T::class.java.cast(owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner))
    }
}
