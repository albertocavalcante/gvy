// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jupyter.core.zmq

import com.github.albertocavalcante.gvy.jupyter.core.protocol.ConnectionFile
import com.github.albertocavalcante.gvy.jupyter.core.security.HmacSigner
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JupyterSecurityHardeningTest {

    @Test
    fun `refuses unsigned non-loopback TCP bind`() {
        val config = ConnectionFile(
            transport = "tcp",
            ip = "0.0.0.0",
            controlPort = 0,
            shellPort = 0,
            stdinPort = 0,
            heartbeatPort = 0,
            iopubPort = 0,
            signatureScheme = ConnectionFile.SUPPORTED_SIGNATURE_SCHEME,
            key = "",
        )
        JupyterConnection(config, HmacSigner("")).use { connection ->
            assertFailsWith<IllegalArgumentException> {
                connection.validateBindPolicy()
            }
        }
    }

    @Test
    fun `refuses unsupported transport protocol`() {
        val config = ConnectionFile(
            transport = "inproc",
            ip = "127.0.0.1",
            controlPort = 0,
            shellPort = 0,
            stdinPort = 0,
            heartbeatPort = 0,
            iopubPort = 0,
            signatureScheme = ConnectionFile.SUPPORTED_SIGNATURE_SCHEME,
            key = "secret",
        )
        JupyterConnection(config, HmacSigner("secret")).use { connection ->
            assertFailsWith<IllegalArgumentException> {
                connection.validateBindPolicy()
            }
        }
    }

    @Test
    fun `allows signed non-loopback TCP bind and unsigned loopback bind`() {
        val signedRemote = ConnectionFile("tcp", "0.0.0.0", 0, 0, 0, 0, 0, "hmac-sha256", "secret")
        JupyterConnection(signedRemote, HmacSigner("secret")).use { it.validateBindPolicy() }

        val unsignedLocal = ConnectionFile("tcp", "127.0.0.1", 0, 0, 0, 0, 0, "hmac-sha256", "")
        JupyterConnection(unsignedLocal, HmacSigner("")).use { it.validateBindPolicy() }
    }

    @Test
    fun `deeply nested JSON content degrades cleanly without stack overflow`() {
        val nested = "{\"a\":".repeat(200) + "1" + "}".repeat(200)
        val wire = WireMessage(
            identities = emptyList(),
            signature = "",
            header = "{}",
            parentHeader = "{}",
            metadata = "{}",
            content = nested,
        )

        val message = wire.toJupyterMessage()

        assertTrue(message.content.isEmpty())
        assertEquals(emptyMap(), message.metadata)
    }
}
