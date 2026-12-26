// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.nativeapi.ParseMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ColdIndexGateTest {
    @Test
    fun `cold medium workspace waits until index completes`(): Unit = runTest {
        val gate = ColdIndexGate()
        val index = gate.arm()
        val waiting = async { gate.await(ParseMode.WORKSPACE, 422, cold = { true }) }
        runCurrent()
        assertFalse(waiting.isCompleted)

        index.finish()
        runCurrent()
        assertTrue(waiting.isCompleted)
        waiting.await()
    }

    @Test
    fun `small warm minimal and unarmed requests do not wait`(): Unit = runTest {
        val gate = ColdIndexGate()
        var evaluated = false
        gate.await(ParseMode.WORKSPACE, 422) {
            evaluated = true
            true
        }
        assertFalse(evaluated, "an inactive gate must not inspect resident facts")
        val index = gate.arm()
        val requests = listOf(
            async { gate.await(ParseMode.MINIMAL, 422, cold = { true }) },
            async { gate.await(ParseMode.WORKSPACE, 64, cold = { true }) },
            async { gate.await(ParseMode.WORKSPACE, 422, cold = { false }) },
            async { gate.await(ParseMode.WORKSPACE, 641, cold = { true }) },
        )
        runCurrent()
        assertTrue(requests.all { it.isCompleted })
        index.finish()
    }

    @Test
    fun `timeout and caller cancellation do not cancel the shared signal`(): Unit = runTest {
        val gate = ColdIndexGate()
        val index = gate.arm()
        val cancelled = async { gate.await(ParseMode.WORKSPACE, 422, cold = { true }) }
        val timed = async { gate.await(ParseMode.WORKSPACE, 422, cold = { true }) }
        runCurrent()
        cancelled.cancelAndJoin()
        advanceTimeBy(ColdIndexGate.MAX_WAIT_MS)
        runCurrent()
        assertTrue(timed.isCompleted)
        timed.await()
        var evaluated = false
        gate.await(ParseMode.WORKSPACE, 422) {
            evaluated = true
            true
        }
        assertFalse(evaluated, "after timeout later requests must not wait for a stuck index")
        index.finish()
    }

    @Test
    fun `replacing an index releases old waiters without completing the replacement`(): Unit = runTest {
        val gate = ColdIndexGate()
        val old = gate.arm()
        val first = async { gate.await(ParseMode.WORKSPACE, 422, cold = { true }) }
        runCurrent()
        val replacement = gate.arm()
        runCurrent()
        assertTrue(first.isCompleted)
        val second = async { gate.await(ParseMode.WORKSPACE, 422, cold = { true }) }
        runCurrent()
        old.finish()
        runCurrent()
        assertFalse(second.isCompleted)
        replacement.finish()
        runCurrent()
        assertTrue(second.isCompleted)
    }
}
