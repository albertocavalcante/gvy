package com.github.albertocavalcante.gvy.gls.compilation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FailedArtifactOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `a current AST-less failure removes prior facts and permits recovery`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        seedWorkspaceAndBufferFacts(fixture)
        fixture.documents.put(fixture.uri, BROKEN, 1)
        fixture.afterParse = { _, parsed ->
            assertNull(parsed.ast, "The real native parser must reach an AST-less failure")
            assertTrue(parsed.diagnostics.isNotEmpty())
        }

        val failed = fixture.service.compile(fixture.uri, BROKEN)

        assertEquals(1, fixture.parseHookHits)
        assertEquals(BROKEN, failed.sourceText)
        assertFalse(failed.isSuccess)
        assertNull(failed.ast)
        fixture.assertEmpty()
        assertNull(fixture.service.getWorkspaceCompiler().getResolvedModule(fixture.uri))

        fixture.documents.remove(fixture.uri)
        seedWorkspaceAndBufferFacts(fixture)
        fixture.assertPublished(fixture.content)
    }

    @Test
    fun `a current AST-less workspace failure removes prior disk facts and permits recovery`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        seedWorkspaceAndBufferFacts(fixture)
        Files.writeString(fixture.path, BROKEN)
        fixture.afterParse = { _, parsed ->
            assertNull(parsed.ast, "The disk failure must be produced by the real native parser")
            assertTrue(parsed.diagnostics.isNotEmpty())
        }

        assertFalse(fixture.service.getWorkspaceCompiler().compileWorkspace().success)

        assertEquals(1, fixture.parseHookHits)
        fixture.assertEmpty()
        assertNull(fixture.service.getWorkspaceCompiler().getResolvedModule(fixture.uri))
        Files.writeString(fixture.path, fixture.content)
        seedWorkspaceAndBufferFacts(fixture)
    }

    @Test
    fun `a retired AST-less failure cannot remove a newer complete publication`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        seedWorkspaceAndBufferFacts(fixture)
        val parsed = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        fixture.afterParse = { _, result ->
            assertNull(result.ast, "The held result must be a real AST-less native failure")
            assertTrue(result.diagnostics.isNotEmpty())
            parsed.complete(Unit)
            assertTrue(release.await(10, TimeUnit.SECONDS), "Release the retired failure")
        }
        val old = async(Dispatchers.Default) { fixture.service.compile(fixture.uri, BROKEN) }
        try {
            parsed.await()
            val newer = "class Example { String currentMember }"
            Files.writeString(fixture.path, newer)
            val compiler = fixture.service.getWorkspaceCompiler()
            assertTrue(compiler.compileWorkspace().success)
            assertTrue(fixture.service.compile(fixture.uri, newer).isSuccess)
            val expected = fixture.assertPublished(newer, "currentMember")
            val currentModule = assertNotNull(compiler.getResolvedModule(fixture.uri))
            assertContains(currentModule.classes.flatMap { it.fields }.map { it.name }, "currentMember")

            release.countDown()
            try {
                val failed = old.await()
                assertEquals(BROKEN, failed.sourceText)
                assertFalse(failed.isSuccess)
                assertNull(failed.ast)
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
            }

            assertEquals(1, fixture.parseHookHits)
            fixture.assertSamePublication(expected)
            fixture.assertPublished(newer, "currentMember")
            assertSame(currentModule, compiler.getResolvedModule(fixture.uri))
        } finally {
            release.countDown()
            old.cancel()
            old.join()
        }
    }

    private suspend fun seedWorkspaceAndBufferFacts(fixture: ArtifactOwnershipFixture) {
        val compiler = fixture.service.getWorkspaceCompiler()
        assertTrue(compiler.compileWorkspace().success)
        assertTrue(fixture.service.compile(fixture.uri, fixture.content).isSuccess)
        fixture.assertPublished(fixture.content)
        assertNotNull(compiler.getResolvedModule(fixture.uri))
    }

    private companion object {
        const val BROKEN = "class Example {"
    }
}
