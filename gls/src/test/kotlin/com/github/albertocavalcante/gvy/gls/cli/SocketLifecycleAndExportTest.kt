// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.albertocavalcante.groovylsp.indexing.IndexFormat
import com.github.albertocavalcante.groovylsp.indexing.IndexWriter
import com.github.albertocavalcante.gvy.gls.GroovyLanguageServer
import com.github.albertocavalcante.gvy.gls.providers.indexing.ExportIndexParams
import com.github.albertocavalcante.gvy.gls.services.IndexExportService
import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

class SocketLifecycleAndExportTest {

    @Test
    fun `constructing LspCommand does not spawn socket worker threads eagerly`() {
        val before = Thread.getAllStackTraces().keys.count { it.name.startsWith("gls-socket-worker-") }
        val command = LspCommand()
        val after = Thread.getAllStackTraces().keys.count { it.name.startsWith("gls-socket-worker-") }

        assertEquals("lsp", command.commandName)
        assertEquals(before, after, "Constructing LspCommand must not eagerly spawn socket worker threads")
    }

    @Test
    fun `socket session shuts down server when client disconnects without sending shutdown`() {
        val server = GroovyLanguageServer(exitProcess = {}, shutdownSharedPools = false)
        assertFalse(server.shutdownRequested)

        LspCommand().runServerSession(
            server = server,
            input = ByteArrayInputStream(ByteArray(0)),
            output = ByteArrayOutputStream(),
            exitJvmOnExit = false,
        )

        assertTrue(server.shutdownRequested, "Socket disconnect must shut down the per-client GroovyLanguageServer")
    }

    @Test
    fun `socket mode closes client socket on exit and serves more than ten sequential clients`() {
        val openSockets = mutableListOf<Socket>()
        bindServerSocket(0).use { serverSocket ->
            val port = serverSocket.localPort
            val serverThread = Thread({ LspCommand().serveSocket(serverSocket) }, "test-lsp-socket-server").apply {
                isDaemon = true
                start()
            }
            try {
                repeat(11) { index ->
                    val client = Socket(InetAddress.getLoopbackAddress(), port)
                    client.soTimeout = 5_000
                    openSockets += client
                    val input = BufferedInputStream(client.getInputStream())
                    val output = client.getOutputStream()

                    writeLspMessage(
                        output,
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"," +
                            "\"params\":{\"processId\":null,\"rootUri\":null,\"capabilities\":{}}}",
                    )
                    val initializeResponse = readLspResponse(input, expectedId = 1)
                    assertTrue(
                        initializeResponse.has("result"),
                        "Client ${index + 1} expected initialize result: $initializeResponse",
                    )

                    writeLspMessage(output, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"shutdown\"}")
                    val shutdownResponse = readLspResponse(input, expectedId = 2)
                    assertTrue(
                        shutdownResponse.has("result"),
                        "Client ${index + 1} expected shutdown result: $shutdownResponse",
                    )

                    // Send exit while keeping the client end open; the server must close its side promptly.
                    writeLspMessage(output, "{\"jsonrpc\":\"2.0\",\"method\":\"exit\"}")
                    val drainBuffer = ByteArray(256)
                    var sawEof = false
                    while (true) {
                        val read = input.read(drainBuffer)
                        if (read == -1) {
                            sawEof = true
                            break
                        }
                    }
                    assertTrue(sawEof, "Client ${index + 1} should observe EOF after sending exit")
                }
            } finally {
                openSockets.forEach(::closeQuietly)
                closeQuietly(serverSocket)
                serverThread.join(10_000)
            }
        }
    }

    private fun closeQuietly(closeable: Closeable) {
        runCatching { closeable.close() }.let {}
    }

    private fun writeLspMessage(output: OutputStream, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        output.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun readLspResponse(input: BufferedInputStream, expectedId: Int): com.google.gson.JsonObject {
        while (true) {
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                check(header.length < 16 * 1024) { "Response header exceeds limit" }
                val next = input.read()
                check(next >= 0) { "Unexpected EOF while waiting for LSP response id=$expectedId" }
                header.append(next.toChar())
            }
            val length = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE)
                .find(header)?.groupValues?.get(1)?.toInt()
                ?: error("Missing Content-Length in response header: $header")
            val body = input.readNBytes(length)
            check(body.size == length) { "Incomplete response body for id=$expectedId" }
            val json = JsonParser.parseString(body.toString(Charsets.UTF_8)).asJsonObject
            val id = json.get("id")
            if (id != null && id.isJsonPrimitive && id.asInt == expectedId) {
                return json
            }
        }
    }

    @Test
    fun `exportIndex rejects requests before initialize and after shutdown`() {
        val server = GroovyLanguageServer(exitProcess = {}, shutdownSharedPools = false)
        try {
            val preInit = assertThrows<ExecutionException> {
                server.exportIndex(ExportIndexParams(IndexFormat.SCIP, "/tmp/out.scip")).get(5, TimeUnit.SECONDS)
            }
            val preInitError = preInit.cause as ResponseErrorException
            assertEquals(ResponseErrorCode.ServerNotInitialized.value, preInitError.responseError.code)

            server.shutdown().get(10, TimeUnit.SECONDS)

            val postShutdown = assertThrows<ExecutionException> {
                server.exportIndex(ExportIndexParams(IndexFormat.SCIP, "/tmp/out.scip")).get(5, TimeUnit.SECONDS)
            }
            val postShutdownError = postShutdown.cause as ResponseErrorException
            assertEquals(ResponseErrorCode.InvalidRequest.value, postShutdownError.responseError.code)
        } finally {
            server.shutdown().get(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `closeAllWriters closes every writer even when an earlier close throws`() {
        val first = mockk<IndexWriter>()
        val second = mockk<IndexWriter>(relaxed = true)
        every { first.close() } throws IOException("first close failed")

        val service = IndexExportService { null }
        val failure = assertThrows<IOException> {
            service.closeAllWriters(listOf(first, second))
        }

        assertEquals("first close failed", failure.message)
        verify(exactly = 1) { first.close() }
        verify(exactly = 1) { second.close() }
    }
}
