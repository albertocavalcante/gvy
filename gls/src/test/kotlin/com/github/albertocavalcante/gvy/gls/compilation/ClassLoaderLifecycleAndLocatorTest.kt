// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import groovy.lang.GroovyClassLoader
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.CompilationUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class ClassLoaderLifecycleAndLocatorTest {

    @Test
    fun `compilationLocatorCandidates tolerates opaque untitled URIs`() {
        val uri = URI.create("untitled:Untitled-1")
        val candidates = compilationLocatorCandidates(uri, null)

        assertEquals(setOf("untitled:Untitled-1"), candidates)
    }

    @Test
    fun `compile closes per-parse classLoader when syntax error yields no AST`(): Unit = runBlocking {
        val createdLoaders = CopyOnWriteArrayList<GroovyClassLoader>()
        val service = GroovyCompilationService(
            workerSessionDecorator = { delegate ->
                trackingSession(delegate) { result ->
                    val trackedLoader = mockk<GroovyClassLoader>(relaxed = true)
                    val trackedUnit = mockk<CompilationUnit>(relaxed = true) {
                        every { classLoader } returns trackedLoader
                    }
                    createdLoaders += trackedLoader
                    result.copy(compilationUnit = trackedUnit)
                }
            },
        )
        try {
            val uri = URI.create("file:///Broken.groovy")
            val result = service.compile(uri, "class Broken { def x = [ }")

            assertEquals(null, result.ast)
            assertTrue(createdLoaders.isNotEmpty(), "Expected parser session to run")
            createdLoaders.forEach { loader ->
                verify(atLeast = 1) { loader.close() }
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `compile closes per-parse classLoader when compile is retired before publication`(): Unit = runBlocking {
        val createdLoaders = CopyOnWriteArrayList<GroovyClassLoader>()
        lateinit var service: GroovyCompilationService
        val uri = URI.create("file:///Retired.groovy")
        service = GroovyCompilationService(
            workerSessionDecorator = { delegate ->
                trackingSession(delegate) { result ->
                    // Retire the compile's ownership ticket before performCompilation publishes it.
                    service.invalidateCache(uri)
                    val trackedLoader = mockk<GroovyClassLoader>(relaxed = true)
                    val trackedUnit = mockk<CompilationUnit>(relaxed = true) {
                        every { classLoader } returns trackedLoader
                    }
                    createdLoaders += trackedLoader
                    result.copy(compilationUnit = trackedUnit)
                }
            },
        )
        try {
            val result = service.compile(uri, "class Retired {}")

            assertNotNull(result.ast)
            assertTrue(createdLoaders.isNotEmpty(), "Expected parser session to run")
            createdLoaders.forEach { loader ->
                verify(atLeast = 1) { loader.close() }
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `shutdown closes cached compilation classloaders`(): Unit = runBlocking {
        val createdLoaders = CopyOnWriteArrayList<GroovyClassLoader>()
        val service = GroovyCompilationService(
            workerSessionDecorator = { delegate ->
                trackingSession(delegate) { result ->
                    val trackedLoader = mockk<GroovyClassLoader>(relaxed = true)
                    val trackedUnit = mockk<CompilationUnit>(relaxed = true) {
                        every { classLoader } returns trackedLoader
                    }
                    createdLoaders += trackedLoader
                    result.copy(compilationUnit = trackedUnit)
                }
            },
        )
        val uri = URI.create("file:///ShutdownClose.groovy")
        service.compile(uri, "class ShutdownClose {}")

        assertEquals(1, createdLoaders.size)
        verify(exactly = 0) { createdLoaders.single().close() }

        service.shutdown()
        verify(exactly = 1) { createdLoaders.single().close() }
    }

    @Test
    fun `LanguageEngineManager keeps leased classLoader open until active reader exits`(@TempDir tempDir: Path) {
        val jarPath = tempDir.resolve("sample.jar")
        createSampleJar(jarPath, "sample/Pinned.class")

        val workspaceManager = WorkspaceManager()
        workspaceManager.updateDependencies(listOf(jarPath))
        val service = GroovyCompilationService(workspaceManager = workspaceManager)
        val manager = LanguageEngineManager(
            compilationService = service,
            parser = GroovyParserFacade(),
            parentClassLoader = ClassLoader.getPlatformClassLoader(),
            workspaceManager = workspaceManager,
        )

        val readerEntered = CountDownLatch(1)
        val allowReaderExit = CountDownLatch(1)
        val resourceFoundAfterInvalidate = CountDownLatch(1)
        var capturedLoader: URLClassLoader? = null

        try {
            val readerThread = Thread {
                manager.withClassLoader { loader ->
                    capturedLoader = loader as? URLClassLoader
                    readerEntered.countDown()
                    assertTrue(allowReaderExit.await(5, TimeUnit.SECONDS))
                    // If invalidateClassLoader had closed the loader eagerly, reading from the JAR fails.
                    val stream = loader.getResourceAsStream("sample/Pinned.class")
                    assertNotNull(stream, "Pinned URLClassLoader must stay readable while leased")
                    stream?.close()
                    resourceFoundAfterInvalidate.countDown()
                }
            }
            readerThread.start()
            assertTrue(readerEntered.await(5, TimeUnit.SECONDS))

            // Invalidate concurrently while the reader holds the lease.
            manager.invalidateClassLoader()
            allowReaderExit.countDown()
            readerThread.join(5_000)

            assertTrue(resourceFoundAfterInvalidate.await(5, TimeUnit.SECONDS))
            assertNotNull(capturedLoader)
        } finally {
            service.shutdown()
        }
    }

    private fun trackingSession(delegate: WorkerSession, transform: (ParseResult) -> ParseResult): WorkerSession =
        object : WorkerSession by delegate {
            override fun parse(request: ParseRequest): ParseResult = transform(delegate.parse(request))
        }

    private fun createSampleJar(jarPath: Path, entryName: String) {
        JarOutputStream(Files.newOutputStream(jarPath)).use { jar ->
            jar.putNextEntry(JarEntry(entryName))
            jar.write(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
            jar.closeEntry()
        }
    }
}
