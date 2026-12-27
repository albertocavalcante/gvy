// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.nativeapi.ParseMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** A short, optional wait for the active startup disk index; never waits for dependency resolution. */
internal class ColdIndexGate {
    class Index internal constructor(private val ready: CompletableDeferred<Unit>) {
        fun finish() {
            ready.complete(Unit)
        }
    }

    private var active: CompletableDeferred<Unit>? = null
    private var accepting = false

    /** Replacing a startup releases its waiters; the old owner cannot finish its replacement. */
    fun arm(): Index {
        val next = CompletableDeferred<Unit>()
        val previous = synchronized(this) {
            accepting = true
            active.also { active = next }
        }
        // Completion may resume an unconfined waiter: never run it under the gate monitor.
        previous?.complete(Unit)
        return Index(next)
    }

    suspend fun await(mode: ParseMode, sourceCount: Int, missing: () -> Int): Boolean {
        if (mode != ParseMode.WORKSPACE || sourceCount <= MAX_FRESH_CONVERSIONS ||
            sourceCount > MAX_INTERACTIVE_SOURCES
        ) {
            return false
        }
        val ready = synchronized(this) { active.takeIf { accepting } } ?: return false
        if (ready.isCompleted) return false
        val initial = missing()
        if (initial <= MAX_FRESH_CONVERSIONS) return false
        awaitProgress(ready, initial, missing)
        return true
    }

    private suspend fun awaitProgress(ready: CompletableDeferred<Unit>, initial: Int, missing: () -> Int) {
        var remaining = initial
        var wait = MAX_WAIT_MS
        var elapsed = 0L
        while (withTimeoutOrNull(wait) { ready.await() } == null && !ready.isCompleted) {
            elapsed += wait
            val current = missing()
            val timedOut = current >= remaining || elapsed >= MAX_TOTAL_WAIT_MS
            if (timedOut) {
                // Stop admitting new waiters without releasing other targets that are still making progress.
                // Keep the signal so finish or replacement can still release those waiters.
                synchronized(this) { if (active === ready) accepting = false }
            }
            if (timedOut || current <= MAX_FRESH_CONVERSIONS) break
            remaining = current
            wait = minOf(EXTENSION_MS, MAX_TOTAL_WAIT_MS - elapsed)
        }
    }

    companion object {
        const val MAX_WAIT_MS = 10_000L
        const val EXTENSION_MS = 5_000L
        const val MAX_TOTAL_WAIT_MS = 20_000L
    }
}
