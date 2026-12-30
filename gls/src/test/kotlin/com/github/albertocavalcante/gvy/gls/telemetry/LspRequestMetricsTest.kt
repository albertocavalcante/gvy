// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.telemetry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class LspRequestMetricsTest {
    @Test
    fun `empty metrics snapshot reports zeros`() {
        val metrics = LspRequestMetrics()

        assertEquals(RequestLatencyStats(totalRequests = 0L, slowRequests = 0L, maxDurationMs = 0L), metrics.snapshot())
    }

    @Test
    fun `record tracks total requests slow threshold boundary and max duration`() {
        val slowEvents = mutableListOf<Pair<String, Long>>()
        val metrics = LspRequestMetrics(
            slowThresholdMs = 500L,
            onSlowRequest = { method, durationMs -> slowEvents += method to durationMs },
        )

        metrics.record("textDocument/hover", 120L)
        metrics.record("textDocument/completion", 499L)
        metrics.record("textDocument/definition", 500L)
        metrics.record("textDocument/references", 750L)
        metrics.record("textDocument/rename", -10L)

        assertEquals(
            RequestLatencyStats(totalRequests = 5L, slowRequests = 2L, maxDurationMs = 750L),
            metrics.snapshot(),
        )
        assertEquals(
            listOf("textDocument/definition" to 500L, "textDocument/references" to 750L),
            slowEvents,
        )
    }

    @Test
    fun `measure records elapsed latency using injected clock and propagates failures`(): Unit = runBlocking {
        val clockNanos = AtomicLong(10_000_000L)
        val slowEvents = mutableListOf<Pair<String, Long>>()
        val metrics = LspRequestMetrics(
            slowThresholdMs = 500L,
            nanoTime = clockNanos::get,
            onSlowRequest = { method, durationMs -> slowEvents += method to durationMs },
        )

        val value = metrics.measure("textDocument/hover") {
            clockNanos.addAndGet(650_000_000L)
            "ok"
        }
        assertEquals("ok", value)

        assertFailsWith<CancellationException> {
            metrics.measure("textDocument/completion") {
                clockNanos.addAndGet(100_000_000L)
                throw CancellationException("cancelled")
            }
        }

        assertEquals(
            RequestLatencyStats(totalRequests = 2L, slowRequests = 1L, maxDurationMs = 650L),
            metrics.snapshot(),
        )
        assertEquals(listOf("textDocument/hover" to 650L), slowEvents)
    }

    @Test
    fun `future measures suspending request and returns result`(): Unit = runBlocking {
        val clockNanos = AtomicLong(0L)
        val metrics = LspRequestMetrics(
            slowThresholdMs = 500L,
            nanoTime = clockNanos::get,
            onSlowRequest = { _, _ -> },
        )

        val result = withTimeout(5.seconds) {
            metrics.future(this, "textDocument/documentSymbol") {
                clockNanos.addAndGet(250_000_000L)
                42
            }.await()
        }

        assertEquals(42, result)
        assertEquals(
            RequestLatencyStats(totalRequests = 1L, slowRequests = 0L, maxDurationMs = 250L),
            metrics.snapshot(),
        )
    }

    @Test
    fun `concurrent record calls preserve exact totals and peak duration`() {
        val metrics = LspRequestMetrics(slowThresholdMs = 500L, onSlowRequest = { _, _ -> })
        val threadCount = 8
        val iterationsPerThread = 50
        val executor = Executors.newFixedThreadPool(threadCount)
        val latch = CountDownLatch(threadCount)

        repeat(threadCount) { threadId ->
            executor.submit {
                try {
                    repeat(iterationsPerThread) { i ->
                        val duration = if (i % 2 == 0) 100L + threadId else 600L + threadId
                        metrics.record("textDocument/hover", duration)
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS))
        executor.shutdown()

        val total = (threadCount * iterationsPerThread).toLong()
        val snapshot = metrics.snapshot()
        assertEquals(total, snapshot.totalRequests)
        assertEquals(total / 2L, snapshot.slowRequests)
        assertEquals(600L + (threadCount - 1), snapshot.maxDurationMs)
    }
}
