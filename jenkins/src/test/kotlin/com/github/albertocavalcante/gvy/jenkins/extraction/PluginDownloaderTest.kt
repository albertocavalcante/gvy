// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.extraction

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.test.assertFailsWith

class PluginDownloaderTest {

    @Test
    fun `download fetches plugin from releases`(@TempDir cacheDir: Path): Unit = runTest {
        val mockEngine = MockEngine {
            respond(
                content = ByteReadChannel("mock-content"),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/java-archive"),
            )
        }
        mockEngine.withClient { client ->
            val downloader = PluginDownloader(cacheDir, client)
            val path = downloader.download("workflow-basic-steps", "2.18")

            assertTrue(path.exists())
            assertEquals("workflow-basic-steps-2.18.hpi", path.name)
        }
    }

    @Test
    fun `download rejects invalid coordinates before touching cache or network`(@TempDir cacheDir: Path): Unit =
        runTest {
            val engine = MockEngine { respond(content = ByteReadChannel("unexpected"), status = HttpStatusCode.OK) }
            engine.withClient { client ->
                val downloader = PluginDownloader(cacheDir, client)
                val invalidSegments = listOf(
                    "", ".", "..", "../escape", "foo/bar", "foo\\bar", "x%2f", "a?b", "a#b", "a:b", "a b",
                )
                invalidSegments.forEach { invalid ->
                    assertFailsWith<IllegalArgumentException> { downloader.download(invalid, "1") }
                    assertFailsWith<IllegalArgumentException> { downloader.download("safe", invalid) }
                }
            }
            assertEquals(0, engine.requestHistory.size)
            assertEquals(0L, Files.list(cacheDir).use { it.count() })
        }

    @Test
    fun `download refuses symbolic link cache entries`(@TempDir tempDir: Path): Unit = runTest {
        val cacheDir = Files.createDirectory(tempDir.resolve("cache"))
        val outside = Files.writeString(tempDir.resolve("outside.hpi"), "unrelated")
        val link = cacheDir.resolve("safe-1.hpi")
        val linked = runCatching { Files.createSymbolicLink(link, outside) }.isSuccess
        assumeTrue(linked, "symbolic links are unavailable")

        val engine = MockEngine { respond(content = ByteReadChannel("unexpected"), status = HttpStatusCode.OK) }
        engine.withClient { client ->
            val downloader = PluginDownloader(cacheDir, client)
            assertFailsWith<PluginDownloadException> { downloader.download("safe", "1") }
        }

        assertEquals(0, engine.requestHistory.size)
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("unrelated", Files.readString(outside))
    }

    @Test
    fun `download refuses a directory and an oversized existing cache entry`(@TempDir cacheDir: Path): Unit = runTest {
        val directory = Files.createDirectory(cacheDir.resolve("safe-1.hpi"))
        val oversized = Files.writeString(cacheDir.resolve("safe-2.hpi"), "123456789")
        val engine = MockEngine { respond(content = ByteReadChannel("unexpected"), status = HttpStatusCode.OK) }

        engine.withClient { client ->
            val downloader = PluginDownloader(cacheDir, client, ownsHttpClient = false, maxDownloadBytes = 8)
            assertFailsWith<PluginDownloadException> { downloader.download("safe", "1") }
            assertFailsWith<PluginDownloadException> { downloader.download("safe", "2") }
        }

        assertEquals(0, engine.requestHistory.size)
        assertTrue(Files.isDirectory(directory))
        assertEquals("123456789", Files.readString(oversized))
    }

    @Test
    fun `download accepts an exact limit and reuses the cached file`(@TempDir cacheDir: Path): Unit = runTest {
        val engine = MockEngine {
            respond(content = ByteReadChannel("12345678"), status = HttpStatusCode.OK)
        }
        engine.withClient { client ->
            val downloader = PluginDownloader(cacheDir, client, ownsHttpClient = false, maxDownloadBytes = 8)
            val path = downloader.download("safe", "1")

            assertEquals("12345678", Files.readString(path))
            assertEquals(path, downloader.download("safe", "1"))
            assertEquals(1, engine.requestHistory.size)
            assertEquals(1L, Files.list(cacheDir).use { it.count() })
        }
    }

    @Test
    fun `oversized chunked downloads leave no partial or cached file`(@TempDir cacheDir: Path): Unit = runTest {
        val engine = MockEngine {
            respond(content = ByteReadChannel("x".repeat(DEFAULT_BUFFER_SIZE + 1)), status = HttpStatusCode.OK)
        }
        engine.withClient { client ->
            val downloader = PluginDownloader(
                cacheDir,
                client,
                ownsHttpClient = false,
                maxDownloadBytes = DEFAULT_BUFFER_SIZE.toLong(),
            )
            assertFailsWith<PluginDownloadException> { downloader.download("safe", "1") }
        }
        assertEquals(0L, Files.list(cacheDir).use { it.count() })
    }

    @Test
    fun `oversized declared downloads leave no cache entry`(@TempDir cacheDir: Path): Unit = runTest {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel("short"),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentLength, "9"),
            )
        }
        engine.withClient { client ->
            val downloader = PluginDownloader(cacheDir, client, ownsHttpClient = false, maxDownloadBytes = 8)
            assertFailsWith<PluginDownloadException> { downloader.download("safe", "1") }
        }
        assertEquals(0L, Files.list(cacheDir).use { it.count() })
    }

    @Test
    fun `download tries workflow fallback after a non-success response`(@TempDir cacheDir: Path): Unit = runTest {
        val engine = MockEngine { request ->
            if (request.url.toString().contains("/plugins/workflow/")) {
                respond(content = ByteReadChannel("plugin"), status = HttpStatusCode.OK)
            } else {
                respond(content = ByteReadChannel("missing"), status = HttpStatusCode.NotFound)
            }
        }
        engine.withClient { client ->
            val downloader = PluginDownloader(cacheDir, client)
            val path = downloader.download("workflow-safe", "1")

            assertEquals("plugin", Files.readString(path))
            assertEquals(2, engine.requestHistory.size)
            assertEquals(1L, Files.list(cacheDir).use { it.count() })
        }
    }

    @Test
    fun `cancellation during streaming removes the partial file`(@TempDir cacheDir: Path): Unit = runBlocking {
        val body = ByteChannel(autoFlush = true)
        body.writeFully("partial".encodeToByteArray())
        val engine = MockEngine { respond(content = body, status = HttpStatusCode.OK) }

        engine.withClient { client ->
            val downloader = PluginDownloader(cacheDir, client)
            val download = launch { downloader.download("workflow-safe", "1") }
            try {
                // The response remains open. Wait for actual bytes on disk before cancelling the reader.
                withTimeout(10_000) {
                    while (!Files.list(cacheDir).use { files -> files.anyMatch { Files.size(it) > 0 } }) {
                        delay(10)
                    }
                }
            } finally {
                download.cancelAndJoin()
            }

            assertTrue(download.isCancelled)
            assertEquals(1, engine.requestHistory.size, "Cancelled requests must not try fallback URLs")
            assertEquals(0L, Files.list(cacheDir).use { it.count() })
        }
    }

    @Test
    fun `download refuses disallowed redirects before sending`(@TempDir cacheDir: Path): Unit = runTest {
        val targets = listOf(
            "https://127.0.0.1/evil.hpi",
            "https://[fd12:3456:789a::1]/evil.hpi",
            "http://repo.jenkins-ci.org/downgraded.hpi",
        )
        for (location in targets) {
            val engine = MockEngine { request ->
                if (request.url.host == "repo.jenkins-ci.org" && request.url.protocol.name == "https") {
                    respond(
                        content = ByteReadChannel.Empty,
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, location),
                    )
                } else {
                    error("Must not send request to disallowed redirect target: ${request.url}")
                }
            }
            engine.use { mock ->
                HttpClient(mock) { followRedirects = false }.use { client ->
                    val downloader = PluginDownloader(cacheDir, client)
                    assertFailsWith<PluginDownloadException> { downloader.download("safe", "1") }
                }
            }
            assertTrue(
                engine.requestHistory.all {
                    it.url.host == "repo.jenkins-ci.org" && it.url.protocol.name == "https"
                },
            )
        }
        assertEquals(0L, Files.list(cacheDir).use { it.count() })
    }

    @Test
    fun `download follows valid HTTPS redirects to public mirror`(@TempDir cacheDir: Path): Unit = runTest {
        val engine = MockEngine { request ->
            if (request.url.host == "repo.jenkins-ci.org") {
                respond(
                    content = ByteReadChannel.Empty,
                    status = HttpStatusCode.Found,
                    headers = headersOf(HttpHeaders.Location, "https://get.jenkins.io/plugins/safe/1/safe.hpi"),
                )
            } else {
                respond(content = ByteReadChannel("mirror-plugin"), status = HttpStatusCode.OK)
            }
        }
        engine.use { mock ->
            HttpClient(mock) { followRedirects = false }.use { client ->
                val path = PluginDownloader(cacheDir, client).download("safe", "1")
                assertEquals("mirror-plugin", Files.readString(path))
            }
        }
    }

    @Test
    fun `closing a downloader closes only the HTTP client it owns`(@TempDir cacheDir: Path) {
        val borrowed = mockk<HttpClient>(relaxed = true)
        PluginDownloader(cacheDir, borrowed).close()
        verify(exactly = 0) { borrowed.close() }

        val owned = mockk<HttpClient>(relaxed = true)
        PluginDownloader(cacheDir, owned, ownsHttpClient = true, maxDownloadBytes = 8).close()
        verify(exactly = 1) { owned.close() }
    }

    private suspend fun MockEngine.withClient(block: suspend (HttpClient) -> Unit) {
        use { engine ->
            HttpClient(engine).use { client -> block(client) }
        }
    }
}
