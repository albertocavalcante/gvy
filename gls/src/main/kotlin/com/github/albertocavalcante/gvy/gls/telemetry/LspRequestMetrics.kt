// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.telemetry

import com.github.albertocavalcante.gvy.concurrent.SharedValue
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.future.future
import java.util.concurrent.CompletableFuture

/**
 * Lightweight, privacy-safe recorder for interactive LSP request latency.
 *
 * Tracks total request count, slow request count (`>= [slowThresholdMs]`), and maximum observed duration in
 * milliseconds. When a request exceeds [slowThresholdMs], emits a warning naming only the LSP method and duration
 * — never a document URI, file path, symbol name, or source text.
 */
class LspRequestMetrics(
    private val slowThresholdMs: Long = DEFAULT_SLOW_THRESHOLD_MS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val onSlowRequest: (method: String, durationMs: Long) -> Unit = { method, durationMs ->
        logger.warn { "Slow LSP request: method=$method durationMs=$durationMs" }
    },
) {
    private data class State(
        val totalRequests: Long = 0L,
        val slowRequests: Long = 0L,
        val maxDurationMs: Long = 0L,
    )

    private val state = SharedValue(State())

    /** Launches [block] in [scope] as a [CompletableFuture], recording its elapsed latency under [method]. */
    fun <T> future(
        scope: CoroutineScope,
        method: String,
        block: suspend CoroutineScope.() -> T,
    ): CompletableFuture<T> = scope.future {
        measure(method) { block() }
    }

    /** Executes [block] and records its elapsed duration under [method], even on failure or cancellation. */
    suspend fun <T> measure(method: String, block: suspend () -> T): T {
        val startNanos = nanoTime()
        try {
            return block()
        } finally {
            val durationMs = (nanoTime() - startNanos) / NANOS_PER_MILLI
            record(method, durationMs)
        }
    }

    /** Records a completed request [durationMs] for [method], logging a privacy-safe warning when slow. */
    fun record(method: String, durationMs: Long) {
        val clampedMs = durationMs.coerceAtLeast(0L)
        val isSlow = clampedMs >= slowThresholdMs
        state.update { current ->
            State(
                totalRequests = current.totalRequests + 1L,
                slowRequests = if (isSlow) current.slowRequests + 1L else current.slowRequests,
                maxDurationMs = maxOf(current.maxDurationMs, clampedMs),
            )
        }
        if (isSlow) {
            onSlowRequest(method, clampedMs)
        }
    }

    /** Returns an atomic, privacy-safe snapshot of recorded request latency metrics. */
    fun snapshot(): RequestLatencyStats {
        val current = state.value
        return RequestLatencyStats(
            totalRequests = current.totalRequests,
            slowRequests = current.slowRequests,
            maxDurationMs = current.maxDurationMs,
        )
    }

    companion object {
        const val DEFAULT_SLOW_THRESHOLD_MS = 500L
        private const val NANOS_PER_MILLI = 1_000_000L
        private val logger = KotlinLogging.logger {}
    }
}
