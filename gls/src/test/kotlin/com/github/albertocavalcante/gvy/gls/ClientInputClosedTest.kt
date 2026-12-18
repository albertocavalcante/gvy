// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The client's input ending without `exit` means the client is gone (gvy#2701). */
class ClientInputClosedTest {

    @Test
    fun `input closed without shutdown shuts down then exits 1`() {
        val code = CompletableFuture<Int>()
        val server = GroovyLanguageServer(exitProcess = { code.complete(it) })
        assertFalse(server.shutdownRequested)

        server.onClientInputClosed()

        assertEquals(1, code.get(30, TimeUnit.SECONDS))
        assertTrue(server.shutdownRequested)
        assertTrue(server.shutdown().isDone, "shutdown ran before exit")
    }

    @Test
    fun `input closed after shutdown exits 0`() {
        val code = CompletableFuture<Int>()
        val server = GroovyLanguageServer(exitProcess = { code.complete(it) })
        server.shutdown().get(30, TimeUnit.SECONDS)

        server.onClientInputClosed()

        assertEquals(0, code.get(30, TimeUnit.SECONDS))
    }
}
