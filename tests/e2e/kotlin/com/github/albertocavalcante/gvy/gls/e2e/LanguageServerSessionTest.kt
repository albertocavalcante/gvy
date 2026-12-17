// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.github.albertocavalcante.gvy.gls.testing.client.HarnessLanguageClient
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.lsp4j.jsonrpc.Endpoint
import org.eclipse.lsp4j.jsonrpc.RemoteEndpoint
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class LanguageServerSessionTest {
    @Test
    fun `in-process exit waits for the observed successful exit code`() {
        val server = SessionTestServer()
        inProcessSession(server).use { session ->
            session.server.shutdown().get(EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            session.exit()
        }
        assertThat(server.exitCalls).isEqualTo(1)
    }

    @Test
    fun `an exit before shutdown can explicitly expect the protocol error code`() {
        inProcessSession(SessionTestServer()).use { it.exit(expectedCode = 1) }
    }

    @Test
    fun `in-process exit fails when its observed code differs from the expectation`() {
        inProcessSession(SessionTestServer()).use { session ->
            assertThatThrownBy { session.exit() }
                .isInstanceOf(AssertionError::class.java)
                .hasMessageContaining("code 1 (expected 0)")
        }
    }

    @Test
    fun `an ignored in-process exit times out instead of becoming a successful cleanup`() {
        val server = SessionTestServer()
        val factory = LanguageServerSessionFactory(createServer = { server })
        factory.start(ServerConfig(mode = ServerLaunchMode.InProcess), "ignored-exit").use { session ->
            assertThatThrownBy { session.exit(timeout = Duration.ofMillis(EXIT_WAIT_MS)) }
                .isInstanceOf(TimeoutException::class.java)
        }
    }

    @Test
    fun `subprocess exit validates the reported process exit status`() {
        processSession(ControlledProcess(code = 0)).use { it.exit() }
        processSession(ControlledProcess(code = NONZERO_EXIT)).use { session ->
            assertThatThrownBy { session.exit() }
                .isInstanceOf(AssertionError::class.java)
                .hasMessageContaining("code $NONZERO_EXIT (expected 0)")
        }
    }

    @Test
    fun `a subprocess that ignores exit cannot pass through forced teardown`() {
        processSession(ControlledProcess(code = 0, completed = false)).use { session ->
            assertThatThrownBy { session.exit(timeout = Duration.ofMillis(EXIT_WAIT_MS)) }
                .isInstanceOf(TimeoutException::class.java)
                .hasMessageContaining("did not exit")
        }
    }

    @Test
    fun `closing the server input closes the process stdin once and an in-process server has none`() {
        val process = ExitProcess()
        processSession(process).use { session ->
            session.closeServerInput()
            session.closeServerInput()
        }
        assertThat(process.stdinCloses).isEqualTo(1)

        inProcessSession(SessionTestServer()).use { session ->
            assertThatThrownBy { session.closeServerInput() }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("no stdin")
            assertThatThrownBy { session.awaitProcessExit(Duration.ofMillis(EXIT_WAIT_MS)) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("no process")
        }
    }

    @Test
    fun `awaiting an exit returns the code of a process that already left`() {
        val process = ExitProcess().apply { exit(code = 0) }
        processSession(process).use { session ->
            assertThat(session.awaitProcessExit(Duration.ofSeconds(EXIT_TIMEOUT_SECONDS), expectedCode = 0)).isZero()
            assertThat(session.awaitProcessExit(Duration.ofSeconds(EXIT_TIMEOUT_SECONDS))).isZero()
        }
    }

    @Test
    fun `awaiting an exit compares the code only when one is expected`() {
        processSession(ExitProcess().apply { exit(code = NONZERO_EXIT) }).use { session ->
            assertThat(session.awaitProcessExit(Duration.ofSeconds(EXIT_TIMEOUT_SECONDS))).isEqualTo(NONZERO_EXIT)
            assertThatThrownBy { session.awaitProcessExit(Duration.ofSeconds(EXIT_TIMEOUT_SECONDS), expectedCode = 0) }
                .isInstanceOf(AssertionError::class.java)
                .hasMessageContaining("code $NONZERO_EXIT (expected 0)")
        }
    }

    @Test
    fun `a process still alive after its stdin closed is an assertion failure naming the wait`() {
        val process = ExitProcess()
        processSession(process).use { session ->
            session.closeServerInput()
            assertThatThrownBy { session.awaitProcessExit(Duration.ofMillis(EXIT_WAIT_MS)) }
                .isInstanceOf(AssertionError::class.java)
                .hasMessageMatching("server still alive ${EXIT_WAIT_MS}ms after stdin closed \\(pid unknown\\)")
        }
    }

    @Test
    fun `the still alive message does not blame stdin when it was never closed`() {
        processSession(ExitProcess()).use { session ->
            assertThatThrownBy { session.awaitProcessExit(Duration.ofMillis(EXIT_WAIT_MS)) }
                .isInstanceOf(AssertionError::class.java)
                .hasMessageMatching("server still alive ${EXIT_WAIT_MS}ms \\(pid unknown\\)")
        }
    }

    @Test
    fun `a process that exits after the wait began completes it without a delay`() {
        val process = ExitProcess()
        processSession(process).use { session ->
            val waiting = CompletableFuture.supplyAsync {
                session.awaitProcessExit(Duration.ofSeconds(EXIT_TIMEOUT_SECONDS), expectedCode = 0)
            }
            process.exit(code = 0)
            assertThat(waiting.get(EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isZero()
        }
    }

    @Test
    fun `closing a session without an exit assertion only releases resources`() {
        val server = SessionTestServer()
        inProcessSession(server).use { }
        assertThat(server.exitCalls).isZero()
        assertThat(server.shutdownCalls).isEqualTo(1)
    }

    @Test
    fun `an interrupted scenario releases resources before restoring interruption`() {
        var cleaned = false
        val resources = SessionResources().apply {
            own(
                AutoCloseable {
                    assertThat(Thread.currentThread().isInterrupted).isFalse()
                    cleaned = true
                },
            )
        }
        val session = processSession(ControlledProcess(0), resources)

        Thread.currentThread().interrupt()
        try {
            session.close()
            assertThat(cleaned).isTrue()
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `an interruption suppressed by an earlier cleanup failure is restored without replacing that failure`() {
        val failure = IOException("primary cleanup failure")
        val interruption = InterruptedException("interrupted later cleanup")
        val resources = SessionResources().apply {
            own(AutoCloseable { throw interruption })
            own(AutoCloseable { throw failure })
        }

        try {
            assertThatThrownBy { processSession(ControlledProcess(0), resources).close() }.isSameAs(failure)
            assertThat(failure.suppressed).containsExactly(interruption)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `the audit follows listener completion and cleanup but precedes retention`() {
        val events = mutableListOf<String>()
        val listener = CompletableFuture<Unit>()
        val resources = SessionResources().apply { own(AutoCloseable { events.add("cleanup") }) }
        val session = processSession(ControlledProcess(0), resources, listener)
        val answer = captureHighlightSession(
            session,
            audit = { events.add("audit") },
            retain = { events.add("retain") },
        ) {
            session.exit()
            assertThatThrownBy { session.awaitListener(Duration.ofMillis(EXIT_WAIT_MS)) }
                .isInstanceOf(TimeoutException::class.java)
            assertThat(listener.isCancelled).isFalse()
            listener.complete(Unit)
            "answer"
        }
        assertThat(answer).isEqualTo("answer")
        assertThat(events).containsExactly("cleanup", "audit", "retain")
    }

    @Test
    fun `a stalled listener fails before audit and cleanup still cancels it`() {
        val listener = CompletableFuture<Unit>()
        val resources = SessionResources().apply { own(AutoCloseable { listener.cancel(true) }) }
        val session = processSession(ControlledProcess(0), resources, listener)
        assertThatThrownBy {
            captureHighlightSession(session, { error("unexpected audit") }, {}, Duration.ofMillis(EXIT_WAIT_MS)) {
                session.exit()
            }
        }.isInstanceOf(TimeoutException::class.java)
        assertThat(listener.isCancelled).isTrue()
    }

    @Test
    fun `retention failure is suppressed only when replay already failed`() {
        val replay = IOException("primary")
        val retention = IOException("secondary")
        val session = processSession(ControlledProcess(0))
        assertThatThrownBy {
            captureHighlightSession(session, { error("unexpected audit") }, { throw retention }) { throw replay }
        }.isSameAs(replay)
        assertThat(replay.suppressed).containsExactly(retention)
        val completed = processSession(ControlledProcess(0), listener = CompletableFuture.completedFuture(Unit))
        assertThatThrownBy {
            captureHighlightSession(completed, {}, { throw retention }) { completed.exit() }
        }.isSameAs(retention)
    }

    private fun inProcessSession(server: SessionTestServer): LanguageServerSession =
        LanguageServerSessionFactory(createServer = { onExit -> server.also { it.onExit = onExit } })
            .start(ServerConfig(mode = ServerLaunchMode.InProcess), "exit-outcome")

    private fun processSession(
        process: Process,
        resources: SessionResources = SessionResources(),
        listener: CompletableFuture<Unit>? = null,
    ): LanguageServerSession = LanguageServerSession(
        process = process,
        server = SessionTestServer(),
        client = HarnessLanguageClient(),
        endpoint = RemoteEndpoint(
            {},
            object : Endpoint {
                override fun request(method: String, parameter: Any?): CompletableFuture<*> =
                    CompletableFuture.completedFuture(null)

                override fun notify(method: String, parameter: Any?) = Unit
            },
        ),
        resources = resources,
        listener = listener,
    )

    private class ControlledProcess(private val code: Int, private val completed: Boolean = true) : Process() {
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = code
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = completed
        override fun exitValue(): Int = code
        override fun isAlive(): Boolean = !completed
        override fun destroy() = Unit
    }

    /** A process whose exit the test completes by hand, and which counts how often its stdin was closed. */
    private class ExitProcess : Process() {
        private val exited = CompletableFuture<Process>()
        private var code = 0
        var stdinCloses = 0
            private set

        fun exit(code: Int) {
            this.code = code
            exited.complete(this)
        }

        private val stdin = object : ByteArrayOutputStream() {
            override fun close() {
                stdinCloses++
            }
        }

        override fun getOutputStream() = stdin
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun onExit(): CompletableFuture<Process> = exited
        override fun waitFor(): Int = exited.get().exitValue()
        override fun exitValue(): Int = if (exited.isDone) code else error("still running")
        override fun isAlive(): Boolean = !exited.isDone
        override fun destroy() = Unit
    }

    private companion object {
        const val EXIT_WAIT_MS = 100L
        const val EXIT_TIMEOUT_SECONDS = 5L
        const val NONZERO_EXIT = 7
    }
}
