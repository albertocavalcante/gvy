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

    /** Replacing a startup releases its waiters; the old owner cannot finish its replacement. */
    fun arm(): Index {
        val next = CompletableDeferred<Unit>()
        val previous = synchronized(this) { active.also { active = next } }
        // Completion may resume an unconfined waiter: never run it under the gate monitor.
        previous?.complete(Unit)
        return Index(next)
    }

    suspend fun await(mode: ParseMode, sourceCount: Int, cold: () -> Boolean): Boolean {
        if (mode != ParseMode.WORKSPACE || sourceCount <= MAX_FRESH_CONVERSIONS ||
            sourceCount > MAX_INTERACTIVE_SOURCES
        ) {
            return false
        }
        val ready = synchronized(this) { active } ?: return false
        if (ready.isCompleted || !cold()) return false
        if (withTimeoutOrNull(MAX_WAIT_MS) {
                ready.await()
                true
            } == null
        ) {
            // An index that never starts must not make every later request wait again.
            ready.complete(Unit)
        }
        return true
    }

    companion object {
        const val MAX_WAIT_MS = 10_000L
    }
}
