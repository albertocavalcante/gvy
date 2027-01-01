// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.groovylsp.bsp

import ch.epfl.scala.bsp4j.BuildServer
import ch.epfl.scala.bsp4j.BuildTargetIdentifier
import ch.epfl.scala.bsp4j.Diagnostic
import ch.epfl.scala.bsp4j.Position
import ch.epfl.scala.bsp4j.PublishDiagnosticsParams
import ch.epfl.scala.bsp4j.Range
import ch.epfl.scala.bsp4j.TextDocumentIdentifier
import ch.epfl.scala.bsp4j.WorkspaceBuildTargetsResult
import com.github.groovylsp.bsp.client.BspCapabilities
import com.github.groovylsp.bsp.client.BuildServerConnection
import com.github.groovylsp.bsp.compilation.DiagnosticReporter
import com.github.groovylsp.bsp.model.BuildTargetCache
import com.github.groovylsp.bsp.resolver.CachedResolver
import com.github.groovylsp.bsp.resolver.ClassPathEntry
import com.github.groovylsp.bsp.resolver.ClassPathResolver
import com.github.groovylsp.bsp.resolver.or
import com.github.groovylsp.bsp.transport.SocketTransport
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.fail
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

class BspHardeningTest {

    @Test
    fun `connectUnixSocket connects over Unix domain socket without UnsupportedOperationException`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val serverChannel = runCatching { ServerSocketChannel.open(StandardProtocolFamily.UNIX) }.getOrNull()
        Assumptions.assumeTrue(serverChannel != null, "Unix domain sockets are unavailable in this runtime")
        val channel = checkNotNull(serverChannel)

        // Linux AF_UNIX sun_path is limited to 108 bytes; Bazel sandbox @TempDir paths exceed that limit.
        val shortBase = Path.of("/tmp").takeIf { Files.isDirectory(it) } ?: tempDir
        val socketDir = Files.createTempDirectory(shortBase, "gvy-")
        val socketPath = socketDir.resolve("b.sock")
        val pool = Executors.newSingleThreadExecutor()
        try {
            channel.use { server ->
                server.bind(UnixDomainSocketAddress.of(socketPath))
                val acceptFuture = pool.submit {
                    server.accept().use { accepted ->
                        val buf = ByteBuffer.allocate(4)
                        accepted.read(buf)
                        buf.flip()
                        accepted.write(buf)
                    }
                }
                SocketTransport.connectUnixSocket(socketPath, 5.seconds).use { transport ->
                    assertTrue(transport.isConnected)
                    transport.outputStream.write("ping".toByteArray(Charsets.UTF_8))
                    transport.outputStream.flush()
                    val echoed = transport.inputStream.readNBytes(4).toString(Charsets.UTF_8)
                    assertEquals("ping", echoed)
                }
                acceptFuture.get(5, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
            Files.deleteIfExists(socketPath)
            Files.deleteIfExists(socketDir)
        }
    }

    @Test
    fun `connectUnixSocket supports concurrent blocking read and write without deadlock`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val serverChannel = runCatching { ServerSocketChannel.open(StandardProtocolFamily.UNIX) }.getOrNull()
        Assumptions.assumeTrue(serverChannel != null, "Unix domain sockets are unavailable in this runtime")
        val channel = checkNotNull(serverChannel)

        // Linux AF_UNIX sun_path is limited to 108 bytes; Bazel sandbox @TempDir paths exceed that limit.
        val shortBase = Path.of("/tmp").takeIf { Files.isDirectory(it) } ?: tempDir
        val socketDir = Files.createTempDirectory(shortBase, "gvy-")
        val socketPath = socketDir.resolve("c.sock")
        val pool = Executors.newFixedThreadPool(3)
        try {
            channel.use { server ->
                server.bind(UnixDomainSocketAddress.of(socketPath))
                val acceptFuture = pool.submit {
                    server.accept().use { accepted ->
                        val buf = ByteBuffer.allocate(64)
                        val read = accepted.read(buf)
                        assertTrue(read > 0, "Expected server to read payload, got $read")
                        buf.flip()
                        while (buf.hasRemaining()) {
                            accepted.write(buf)
                        }
                    }
                }
                SocketTransport.connectUnixSocket(socketPath, 5.seconds).use { transport ->
                    val payload = "ping\n"
                    val expectedBytes = payload.toByteArray(Charsets.UTF_8)
                    val readerStarted = CountDownLatch(1)
                    val readerThreadRef = AtomicReference<Thread>()

                    val readerFuture = pool.submit<String> {
                        readerThreadRef.set(Thread.currentThread())
                        readerStarted.countDown()
                        val received = ByteArray(expectedBytes.size)
                        var offset = 0
                        while (offset < received.size) {
                            val n = transport.inputStream.read(received, offset, received.size - offset)
                            assertTrue(n > 0, "Unexpected EOF before echo completed")
                            offset += n
                        }
                        received.toString(Charsets.UTF_8)
                    }

                    assertTrue(readerStarted.await(5, TimeUnit.SECONDS), "Reader thread did not start")
                    awaitReaderInSocketChannelRead(checkNotNull(readerThreadRef.get()))

                    val writerFuture = pool.submit {
                        transport.outputStream.write(expectedBytes)
                        transport.outputStream.flush()
                    }

                    writerFuture.get(5, TimeUnit.SECONDS)
                    assertEquals(payload, readerFuture.get(5, TimeUnit.SECONDS))
                }
                acceptFuture.get(5, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
            Files.deleteIfExists(socketPath)
            Files.deleteIfExists(socketDir)
        }
    }

    @Test
    fun `connectUnixSocket streams handle single-byte IO, zero-length slices, bounds checks, and EOF`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val serverChannel = runCatching { ServerSocketChannel.open(StandardProtocolFamily.UNIX) }.getOrNull()
        Assumptions.assumeTrue(serverChannel != null, "Unix domain sockets are unavailable in this runtime")
        val channel = checkNotNull(serverChannel)

        val shortBase = Path.of("/tmp").takeIf { Files.isDirectory(it) } ?: tempDir
        val socketDir = Files.createTempDirectory(shortBase, "gvy-")
        val socketPath = socketDir.resolve("s.sock")
        val pool = Executors.newSingleThreadExecutor()
        try {
            channel.use { server ->
                server.bind(UnixDomainSocketAddress.of(socketPath))
                val acceptFuture = pool.submit {
                    server.accept().use { accepted ->
                        val buf = ByteBuffer.allocate(2)
                        while (buf.hasRemaining()) {
                            if (accepted.read(buf) == -1) break
                        }
                        buf.flip()
                        while (buf.hasRemaining()) {
                            accepted.write(buf)
                        }
                    }
                }
                SocketTransport.connectUnixSocket(socketPath, 5.seconds).use { transport ->
                    assertEquals(0, transport.inputStream.read(ByteArray(4), 1, 0))
                    transport.outputStream.write(ByteArray(4), 1, 0)
                    assertThrows<IndexOutOfBoundsException> { transport.inputStream.read(ByteArray(4), 3, 2) }
                    assertThrows<IndexOutOfBoundsException> { transport.outputStream.write(ByteArray(4), -1, 1) }

                    transport.outputStream.write(0xFF)
                    transport.outputStream.write(0x41)
                    assertEquals(0xFF, transport.inputStream.read())
                    assertEquals(0x41, transport.inputStream.read())
                    assertEquals(-1, transport.inputStream.read())
                }
                acceptFuture.get(5, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
            Files.deleteIfExists(socketPath)
            Files.deleteIfExists(socketDir)
        }
    }

    @Test
    fun `BuildServerConnection rethrows CancellationException instead of returning Left`(): Unit = runBlocking {
        val neverCompletes = CompletableFuture<WorkspaceBuildTargetsResult>()
        val server = mockk<BuildServer>()
        every { server.workspaceBuildTargets() } returns neverCompletes
        val connection = BuildServerConnection(server, BspCapabilities(mockk(relaxed = true)))

        val started = CompletableDeferred<Unit>()
        val job = async {
            started.complete(Unit)
            connection.workspaceBuildTargets()
        }
        started.await()
        delay(20)
        job.cancel(CancellationException("caller cancelled"))

        assertThrows<CancellationException> {
            job.await()
        }
    }

    @Test
    fun `FirstNonEmptyResolver invalidates CachedResolver when fallback version changes without reading classpath`() {
        var primaryReads = 0
        var fallbackVersion = 10L
        val entryV1 = ClassPathEntry(Path.of("/tmp/v1.jar"))
        val entryV2 = ClassPathEntry(Path.of("/tmp/v2.jar"))

        val primary = object : ClassPathResolver {
            override val classpath: Set<ClassPathEntry>
                get() {
                    primaryReads++
                    return emptySet()
                }
            override val buildScriptClasspath: Set<Path> = emptySet()
            override val currentBuildFileVersion: Long = 10L
        }
        val fallback = object : ClassPathResolver {
            override val classpath: Set<ClassPathEntry>
                get() = if (fallbackVersion == 10L) setOf(entryV1) else setOf(entryV2)
            override val buildScriptClasspath: Set<Path> = emptySet()
            override val currentBuildFileVersion: Long
                get() = fallbackVersion
        }

        val cached = CachedResolver(primary or fallback)
        assertEquals(setOf(entryV1), cached.classpath)
        assertEquals(1, primaryReads)

        // Second hit must not re-read primary.classpath just to check currentBuildFileVersion.
        assertEquals(setOf(entryV1), cached.classpath)
        assertEquals(1, primaryReads)

        // Bumping fallback's version must invalidate the cache.
        fallbackVersion = 20L
        assertEquals(setOf(entryV2), cached.classpath)
        assertEquals(2, primaryReads)
    }

    @Test
    fun `DiagnosticReporter clearFile removes URI from history instead of re-inserting empty entry`() {
        val reporter = DiagnosticReporter()
        val uri = "file:///Example.groovy"
        val received = mutableListOf<PublishDiagnosticsParams>()
        reporter.subscribe { received += it }

        val diag = Diagnostic(Range(Position(0, 0), Position(0, 5)), "boom")
        reporter.report(
            PublishDiagnosticsParams(TextDocumentIdentifier(uri), BuildTargetIdentifier("t1"), listOf(diag), true),
        )
        assertEquals(1, reporter.fileCount())

        reporter.clearFile(uri)

        assertNull(reporter.getDiagnostics(uri), "clearFile must remove the URI from history")
        assertEquals(0, reporter.fileCount())
        assertEquals(2, received.size, "clearFile must still notify observers with empty diagnostics")
        assertTrue(received.last().diagnostics.isEmpty())
    }

    @Test
    fun `BuildTargetCache invalidate does not clobber reverse mapping owned by another target`() {
        val cache = BuildTargetCache()
        val sharedFile = Path.of("/tmp/Shared.groovy")
        val targetA = BuildTargetIdentifier("target-a")
        val targetB = BuildTargetIdentifier("target-b")
        val buildTargetA = ch.epfl.scala.bsp4j.BuildTarget(
            targetA,
            emptyList(),
            emptyList(),
            emptyList(),
            ch.epfl.scala.bsp4j.BuildTargetCapabilities(),
        )
        val buildTargetB = ch.epfl.scala.bsp4j.BuildTarget(
            targetB,
            emptyList(),
            emptyList(),
            emptyList(),
            ch.epfl.scala.bsp4j.BuildTargetCapabilities(),
        )

        cache.updateTargets(listOf(buildTargetA, buildTargetB))
        cache.updateSources(targetA, listOf(sharedFile))
        cache.updateSources(targetB, listOf(sharedFile))

        // Invalidating targetA must not remove targetB's ownership of sharedFile.
        cache.invalidate(targetA)

        assertEquals(targetB, cache.findTargetForSource(sharedFile)?.id)
    }

    private fun awaitReaderInSocketChannelRead(readerThread: Thread) {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadlineNanos) {
            val inRead = readerThread.stackTrace.any { frame ->
                frame.methodName == "read" && frame.className.contains("SocketChannel")
            }
            if (inRead) return
            TimeUnit.MILLISECONDS.sleep(10)
        }
        fail("Reader thread did not enter SocketChannel.read within 2 seconds")
    }
}
