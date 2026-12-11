// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.jayway.jsonpath.Configuration
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

class CliCleanupBudgetTest {
    @Test
    fun `process termination cannot give reader thread exit a fresh cleanup budget`() {
        val now = AtomicLong()
        val process = ExpiringProcess(now, cleanupElapsed = CLEANUP_NANOS)
        val threads = HeldWorkerExit()
        val completed = FutureTask { catchThrowable { execute(process, now, threads.factory) } }
        val caller = Thread(completed).apply { isDaemon = true }

        try {
            caller.start()
            assertThat(threads.exiting.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
            val observed = completed.get(EXPIRED_WAIT_SECONDS, TimeUnit.SECONDS)

            assertThat(observed).isSameAs(process.commandFailure)
            assertThat(observed.suppressed).hasSize(1)
            assertThat(observed.suppressed.single()).hasMessageContaining("resource cleanup is not confirmed")
            assertThat(threads.workers.any(Thread::isAlive)).isTrue()
            assertThat(process.closedStreams).isEqualTo(STREAM_COUNT)
        } finally {
            threads.releaseAndJoin()
            caller.join(JOIN_TIMEOUT_MS)
        }
        assertThat(caller.isAlive).isFalse()
    }

    @Test
    fun `command execution time is not charged to cleanup and actual worker exit is awaited`() {
        val now = AtomicLong()
        val process = ExpiringProcess(now, commandElapsed = COMMAND_NANOS)
        val threads = HeldWorkerExit()
        val completed = FutureTask { catchThrowable { execute(process, now, threads.factory) } }
        val caller = Thread(completed).apply { isDaemon = true }

        try {
            caller.start()
            assertThat(threads.exiting.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
            assertThatThrownBy { completed.get(EARLY_EXIT_WAIT_MS, TimeUnit.MILLISECONDS) }
                .isInstanceOf(TimeoutException::class.java)
            threads.releaseAndJoin()

            assertThat(completed.get(WAIT_SECONDS, TimeUnit.SECONDS)).isSameAs(process.commandFailure)
            assertThat(process.commandFailure.suppressed).isEmpty()
            assertThat(threads.workers.none(Thread::isAlive)).isTrue()
        } finally {
            threads.releaseAndJoin()
            caller.join(JOIN_TIMEOUT_MS)
        }
    }

    private fun execute(process: Process, now: AtomicLong, factory: ThreadFactory) {
        val executor = CliCommandStepExecutor({ OUTPUT_LIMIT }, now::get, factory) { process }
        val context = ScenarioContext(
            definition = ScenarioDefinition(Scenario("cli-budget-control", steps = emptyList()), "scenario.yaml"),
            session = mockk(),
            workspace = ScenarioWorkspace(Path.of(".")),
            jsonPathConfig = Configuration.defaultConfiguration(),
        )
        executor.execute(ScenarioStep.CliCommand("tool", timeoutSeconds = WAIT_SECONDS), context)
    }

    private class HeldWorkerExit {
        val workers = ConcurrentLinkedQueue<Thread>()
        val exiting = CountDownLatch(1)
        private val allowExit = CountDownLatch(1)
        val factory = ThreadFactory { task ->
            Thread {
                task.run()
                exiting.countDown()
                while (allowExit.count > 0) {
                    try {
                        allowExit.await()
                    } catch (_: InterruptedException) {
                        // Model an actual thread epilogue that outlives logical executor termination.
                    }
                }
            }.apply {
                isDaemon = true
                workers.add(this)
            }
        }

        fun releaseAndJoin() {
            allowExit.countDown()
            workers.forEach { it.join(JOIN_TIMEOUT_MS) }
        }
    }

    private class ExpiringProcess(
        private val now: AtomicLong,
        private val commandElapsed: Long = 0,
        private val cleanupElapsed: Long = 0,
    ) : Process() {
        val commandFailure = TimeoutException("controlled command timeout")
        var closedStreams = 0
        private var alive = true
        private var terminationRequested = false
        private fun output(): InputStream = object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() {
                closedStreams++
            }
        }
        private val stdout = output()
        private val stderr = output()
        private val stdin = object : ByteArrayOutputStream() {
            override fun close() {
                closedStreams++
            }
        }

        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = stderr
        override fun getOutputStream(): OutputStream = stdin
        override fun waitFor(): Int = error("Untimed wait is not expected")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (unit == TimeUnit.SECONDS) {
                now.addAndGet(commandElapsed)
                throw commandFailure
            }
            check(terminationRequested) { "Cleanup wait must follow process termination" }
            now.addAndGet(cleanupElapsed)
            alive = false
            return true
        }
        override fun exitValue(): Int = 0
        override fun isAlive(): Boolean = alive
        override fun destroy() {
            terminationRequested = true
        }
        override fun destroyForcibly(): Process = apply { destroy() }
    }

    private companion object {
        const val OUTPUT_LIMIT = 16
        const val STREAM_COUNT = 3
        const val WAIT_SECONDS = 5L
        const val EXPIRED_WAIT_SECONDS = 2L
        const val JOIN_TIMEOUT_MS = 2_000L
        const val EARLY_EXIT_WAIT_MS = 100L
        val CLEANUP_NANOS: Long = TimeUnit.SECONDS.toNanos(5)
        val COMMAND_NANOS: Long = TimeUnit.SECONDS.toNanos(100)
    }
}
