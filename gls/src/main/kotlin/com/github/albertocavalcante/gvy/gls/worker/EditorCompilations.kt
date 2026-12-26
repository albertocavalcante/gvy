// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.worker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull

private const val STARTUP_EDITOR_WAIT_MS = 10_000L

/** Tracks editor compiles without serializing them. Startup waits only for those already active. */
internal class EditorCompilations {
    private val active = mutableSetOf<CompletableDeferred<Unit>>()

    fun enter(): AutoCloseable {
        val done = CompletableDeferred<Unit>()
        synchronized(active) { active.add(done) }
        return AutoCloseable {
            synchronized(active) { active.remove(done) }
            done.complete(Unit)
        }
    }

    suspend fun awaitActive() {
        val prior = synchronized(active) { active.toList() }
        if (prior.isNotEmpty()) withTimeoutOrNull(STARTUP_EDITOR_WAIT_MS) { prior.awaitAll() }
    }
}
