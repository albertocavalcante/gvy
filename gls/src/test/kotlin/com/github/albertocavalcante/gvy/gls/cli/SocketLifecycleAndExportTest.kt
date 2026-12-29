// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.albertocavalcante.groovylsp.indexing.IndexFormat
import com.github.albertocavalcante.groovylsp.indexing.IndexWriter
import com.github.albertocavalcante.gvy.gls.GroovyLanguageServer
import com.github.albertocavalcante.gvy.gls.providers.indexing.ExportIndexParams
import com.github.albertocavalcante.gvy.gls.services.IndexExportService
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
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
