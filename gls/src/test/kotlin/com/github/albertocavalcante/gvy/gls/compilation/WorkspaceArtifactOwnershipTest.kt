package com.github.albertocavalcante.gvy.gls.compilation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkspaceArtifactOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `an old workspace parse cannot overwrite a newer workspace module or semantic document`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val compiler = fixture.service.getWorkspaceCompiler()
        val parsed = CompletableDeferred<Unit>()
        val releaseOld = CountDownLatch(1)
        fixture.afterParse = { _, _ ->
            parsed.complete(Unit)
            assertTrue(releaseOld.await(10, TimeUnit.SECONDS), "Release the old completed parse")
        }
        val old = async { compiler.compileWorkspace() }
        try {
            parsed.await()
            val newer = "class Example { String currentMember }"
            Files.writeString(fixture.path, newer)
            val result = compiler.compileWorkspace()
            assertTrue(result.success)
            val currentModule = assertNotNull(compiler.getResolvedModule(fixture.uri))
            assertContains(currentModule.classes.flatMap { it.fields }.map { it.name }, "currentMember")
            val semantic = assertNotNull(fixture.service.getWorkspaceSymbolIndex())
            val currentDocument = assertNotNull(semantic.getDocument(fixture.uri))
            assertEquals(newer, semantic.getDocumentSnapshot(fixture.uri)?.sourceText)

            releaseOld.countDown()
            try {
                old.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
            }

            assertSame(currentModule, compiler.getResolvedModule(fixture.uri))
            assertSame(currentDocument, semantic.getDocument(fixture.uri))
            assertEquals(newer, semantic.getDocumentSnapshot(fixture.uri)?.sourceText)
            assertEquals(1, fixture.parseHookHits)
        } finally {
            releaseOld.countDown()
            old.cancel()
            old.join()
        }
    }

    @Test
    fun `URI invalidation removes a resolved workspace module`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val compiler = fixture.service.getWorkspaceCompiler()
        compiler.compileWorkspace()
        assertNotNull(compiler.getResolvedModule(fixture.uri))

        fixture.service.invalidateCache(fixture.uri)

        assertNull(compiler.getResolvedModule(fixture.uri))
    }

    @Test
    fun `global clear removes resolved workspace modules`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val compiler = fixture.service.getWorkspaceCompiler()
        compiler.compileWorkspace()
        assertNotNull(compiler.getResolvedModule(fixture.uri))

        fixture.service.clearCaches()

        assertNull(compiler.getResolvedModule(fixture.uri))
    }

    @Test
    fun `a workspace parse retired before publication cannot restore its resolved module`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val compiler = fixture.service.getWorkspaceCompiler()
        fixture.afterParse = { _, _ -> fixture.service.invalidateCache(fixture.uri) }

        try {
            compiler.compileWorkspace()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
        }

        assertEquals(1, fixture.parseHookHits)
        assertNull(compiler.getResolvedModule(fixture.uri))
        fixture.assertEmpty()
    }
}
