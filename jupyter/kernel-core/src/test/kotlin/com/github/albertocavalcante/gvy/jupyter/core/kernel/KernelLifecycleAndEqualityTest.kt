// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jupyter.core.kernel

import com.github.albertocavalcante.gvy.jupyter.core.handlers.ExecuteHandler
import com.github.albertocavalcante.gvy.jupyter.core.handlers.StatusPublisher
import com.github.albertocavalcante.gvy.jupyter.core.kernel.core.KernelExecutor
import com.github.albertocavalcante.gvy.jupyter.core.protocol.ConnectionFile
import com.github.albertocavalcante.gvy.jupyter.core.protocol.Header
import com.github.albertocavalcante.gvy.jupyter.core.protocol.JupyterMessage
import com.github.albertocavalcante.gvy.jupyter.core.protocol.MessageType
import com.github.albertocavalcante.gvy.jupyter.core.security.HmacSigner
import com.github.albertocavalcante.gvy.jupyter.core.zmq.JupyterConnection
import com.github.albertocavalcante.gvy.jupyter.core.zmq.WireMessage
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KernelLifecycleAndEqualityTest {

    @Test
    fun `KernelServer create wires ShutdownHandler to stop server`() {
        val config = ConnectionFile(
            transport = "tcp",
            ip = "127.0.0.1",
            shellPort = 0,
            iopubPort = 0,
            stdinPort = 0,
            controlPort = 0,
            heartbeatPort = 0,
            key = "secret",
            signatureScheme = "hmac-sha256",
        )
        val signer = HmacSigner("secret")
        val executor = mockk<KernelExecutor>(relaxed = true)
        val server = KernelServer.create(config, signer, executor)
        val mockConnection = mockk<JupyterConnection>(relaxed = true)

        try {
            assertTrue(server.isRunning)
            val shutdownHandler = checkNotNull(server.findHandler(MessageType.SHUTDOWN_REQUEST))
            val msg = JupyterMessage.create(MessageType.SHUTDOWN_REQUEST, "session-1").apply {
                content = mapOf("restart" to false)
            }
            shutdownHandler.handle(msg, mockConnection)
            assertFalse(server.isRunning, "ShutdownHandler from KernelServer.create must stop the server")
        } finally {
            server.close()
        }
    }

    @Test
    fun `ExecuteHandler publishes idle even when executor throws AssertionError`() {
        val executor = mockk<KernelExecutor>()
        every { executor.execute(any()) } throws AssertionError("assert failed")
        val statusPublisher = mockk<StatusPublisher>(relaxed = true)
        val connection = mockk<JupyterConnection>(relaxed = true)

        val handler = ExecuteHandler(executor) { statusPublisher }
        val request = JupyterMessage.create(MessageType.EXECUTE_REQUEST, "session-1").apply {
            content = mapOf("code" to "assert false", "silent" to false)
        }

        handler.handle(request, connection)

        verify(exactly = 1) { statusPublisher.publishBusy(request) }
        verify(exactly = 1) { statusPublisher.publishIdle(request) }
    }

    @Test
    fun `JupyterConnection resolveBindAddress preserves IPv6 addresses containing colon zero`() {
        val config = ConnectionFile(
            transport = "tcp",
            ip = "::0",
            shellPort = 0,
            iopubPort = 0,
            stdinPort = 0,
            controlPort = 0,
            heartbeatPort = 0,
            key = "",
            signatureScheme = "hmac-sha256",
        )
        JupyterConnection(config, HmacSigner("")).use { conn ->
            assertEquals("tcp://[::0]:*", conn.resolveBindAddress("tcp://[::0]:0"))
            assertEquals("tcp://127.0.0.1:5555", conn.resolveBindAddress("tcp://127.0.0.1:5555"))
        }
    }

    @Test
    fun `WireMessage and JupyterMessage compare ByteArray frames by content and isolate reply identities`() {
        val w1 = WireMessage(
            identities = listOf("id-1".toByteArray(Charsets.UTF_8)),
            signature = "sig",
            header = "{}",
            parentHeader = "{}",
            metadata = "{}",
            content = "{}",
            buffers = listOf(byteArrayOf(1, 2, 3)),
        )
        val w2 = WireMessage(
            identities = listOf("id-1".toByteArray(Charsets.UTF_8)),
            signature = "sig",
            header = "{}",
            parentHeader = "{}",
            metadata = "{}",
            content = "{}",
            buffers = listOf(byteArrayOf(1, 2, 3)),
        )
        assertEquals(w1, w2)
        assertEquals(w1.hashCode(), w2.hashCode())

        val header = Header(
            msgId = "m1",
            session = "s1",
            date = "2026-01-01T00:00:00.000Z",
            msgType = "execute_request",
        )
        val req = JupyterMessage(header = header, identities = mutableListOf("client".toByteArray(Charsets.UTF_8)))
        val sameReq = JupyterMessage(header = header, identities = mutableListOf("client".toByteArray(Charsets.UTF_8)))
        assertEquals(req, sameReq)
        assertEquals(req.hashCode(), sameReq.hashCode())

        val reply = req.createReply(MessageType.EXECUTE_REPLY)
        reply.identities.add("extra".toByteArray(Charsets.UTF_8))
        assertEquals(1, req.identities.size, "Mutating reply identities must not mutate request identities")
        assertNotEquals(req.identities.size, reply.identities.size)
    }
}
