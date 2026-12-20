// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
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

    @Test
    fun `concurrent input closed calls exit once with code 1`() {
        val exits = CopyOnWriteArrayList<Int>()
        val taskQueued = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = GroovyLanguageServer(
            exitProcess = { exits.add(it) },
            // Holds shutdown open so the second caller arrives while the first is waiting on it.
            shutdownExecutor = Executor { task ->
                taskQueued.countDown()
                Thread {
                    release.await()
                    task.run()
                }.apply { isDaemon = true }.start()
            },
        )
        val first = Thread { server.onClientInputClosed() }.apply { isDaemon = true }
        first.start()
        assertTrue(taskQueued.await(30, TimeUnit.SECONDS), "first caller started shutdown")

        val second = Thread { server.onClientInputClosed() }.apply { isDaemon = true }
        val secondReturnedEarly: Boolean
        try {
            second.start()
            second.join(TimeUnit.SECONDS.toMillis(5))
            secondReturnedEarly = !second.isAlive
        } finally {
            release.countDown()
        }
        first.join(TimeUnit.SECONDS.toMillis(30))
        second.join(TimeUnit.SECONDS.toMillis(30))

        assertTrue(secondReturnedEarly, "a second caller must not wait for or repeat the exit")
        assertEquals(listOf(1), exits.toList(), "one exit, unclean")
    }
}
