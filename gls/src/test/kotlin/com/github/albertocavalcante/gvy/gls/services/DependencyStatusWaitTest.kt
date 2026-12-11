// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.gls.gradle.DependencyManager.Publication
import com.github.albertocavalcante.gvy.gls.gradle.DependencyManager.State
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class DependencyStatusWaitTest {
    private val warning = ResolutionStatus.Warning("ZERO_DEPENDENCIES", "declared dependencies unavailable")

    /** Returns [publications] in order, repeating the last one; time advances only when the wait sleeps. */
    private class Script(vararg publications: Publication?) {
        private val remaining = ArrayDeque(publications.toList())
        var now = 0L
        var sleeps = 0

        fun next(): Publication? = if (remaining.size > 1) remaining.removeFirst() else remaining.first()

        fun sleep(millis: Long) {
            sleeps++
            now += millis
        }
    }

    private fun Script.await(timeoutMillis: Long = 10_000): ResolutionStatus? =
        awaitTerminalStatus(timeoutMillis, this::next, clock = { now }, sleep = this::sleep)

    @Test
    fun `returns the terminal status once the attempt finishes`() {
        val script = Script(Publication(State.IN_PROGRESS), Publication(State.COMPLETED, warning))
        assertEquals(warning, script.await())
        assertEquals(1, script.sleeps)
    }

    @Test
    fun `a momentary NOT_STARTED during a refresh does not end the wait`() {
        val script = Script(
            Publication(State.IN_PROGRESS),
            Publication(State.NOT_STARTED),
            Publication(State.IN_PROGRESS),
            Publication(State.COMPLETED, ResolutionStatus.Success),
        )
        assertEquals(ResolutionStatus.Success, script.await())
    }

    @Test
    fun `an attempt that stays NOT_STARTED ends the wait without a status`() {
        val script = Script(Publication(State.IN_PROGRESS), Publication(State.NOT_STARTED))
        assertNull(script.await())
        assertEquals(2, script.sleeps)
    }

    @Test
    fun `a wait that times out has no status`() {
        val script = Script(Publication(State.IN_PROGRESS))
        assertNull(script.await(timeoutMillis = 1_000))
        assertEquals(10, script.sleeps)
    }

    @Test
    fun `no dependency manager means no status and no wait`() {
        val script = Script(null)
        assertNull(script.await())
        assertEquals(0, script.sleeps)
    }

    @Test
    fun `an interrupt ends the wait and leaves the flag cleared`() {
        Thread.currentThread().interrupt()
        try {
            assertFailsWith<InterruptedException> {
                awaitTerminalStatus(10_000, { Publication(State.IN_PROGRESS) })
            }
            assertFalse(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
