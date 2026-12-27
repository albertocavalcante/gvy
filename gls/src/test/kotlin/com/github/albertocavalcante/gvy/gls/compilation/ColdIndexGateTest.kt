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
        val waiting = async { gate.await(ParseMode.WORKSPACE, 422, missing = { 100 }) }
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
            100
        }
        assertFalse(evaluated, "an inactive gate must not inspect resident facts")
        val index = gate.arm()
        val requests = listOf(
            async { gate.await(ParseMode.MINIMAL, 422, missing = { 100 }) },
            async { gate.await(ParseMode.WORKSPACE, 64, missing = { 100 }) },
            async { gate.await(ParseMode.WORKSPACE, 422, missing = { 0 }) },
            async { gate.await(ParseMode.WORKSPACE, 641, missing = { 100 }) },
        )
        runCurrent()
        assertTrue(requests.all { it.isCompleted })
        index.finish()
    }

    @Test
    fun `timeout and caller cancellation do not cancel the shared signal`(): Unit = runTest {
        val gate = ColdIndexGate()
        val index = gate.arm()
        val cancelled = async { gate.await(ParseMode.WORKSPACE, 422, missing = { 100 }) }
        val timed = async { gate.await(ParseMode.WORKSPACE, 422, missing = { 100 }) }
        runCurrent()
        cancelled.cancelAndJoin()
        advanceTimeBy(ColdIndexGate.MAX_WAIT_MS)
        runCurrent()
        assertTrue(timed.isCompleted)
        timed.await()
        var evaluated = false
        gate.await(ParseMode.WORKSPACE, 422) {
            evaluated = true
            100
        }
        assertFalse(evaluated, "after timeout later requests must not wait for a stuck index")
        index.finish()
    }

    @Test
    fun `progress extends the wait only until the next stalled window`(): Unit = runTest {
        val gate = ColdIndexGate()
        val index = gate.arm()
        var missing = 100
        val waiting = async { gate.await(ParseMode.WORKSPACE, 100, missing = { missing }) }
        runCurrent()
        missing = 90
        advanceTimeBy(10_000)
        runCurrent()
        assertFalse(waiting.isCompleted)
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(waiting.isCompleted)
        waiting.await()
        var checked = false
        gate.await(ParseMode.WORKSPACE, 100) {
            checked = true
            100
        }
        assertFalse(checked, "a stalled index must not make later requests wait")
        index.finish()
    }

    @Test
    fun `a stalled target cannot release a progressing waiter`(): Unit = runTest {
        val gate = ColdIndexGate()
        gate.arm()
        var missing = 100
        val stalled = async { gate.await(ParseMode.WORKSPACE, 100) { 100 } }
        val progressing = async { gate.await(ParseMode.WORKSPACE, 100) { missing } }
        runCurrent()
        missing = 90
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(stalled.isCompleted)
        assertFalse(progressing.isCompleted)
        assertFalse(gate.await(ParseMode.WORKSPACE, 100) { 100 }, "subsequent requests cannot wait indefinitely")
        gate.arm()
        runCurrent()
        assertTrue(progressing.isCompleted, "a replacement must still release existing waiters")
    }

    @Test
    fun `progress is capped and warm enough inputs do not extend`(): Unit = runTest {
        val gate = ColdIndexGate()
        gate.arm()
        var missing = 100
        val waiting = async { gate.await(ParseMode.WORKSPACE, 100, missing = { missing }) }
        runCurrent()
        missing = 90
        advanceTimeBy(10_000)
        runCurrent()
        assertFalse(waiting.isCompleted)
        missing = 80
        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(waiting.isCompleted)
        missing = 70
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(waiting.isCompleted)
        waiting.await()

        val index = gate.arm()
        missing = 100
        var otherMissing = 100
        val other = async { gate.await(ParseMode.WORKSPACE, 100) { otherMissing } }
        val warmed = async { gate.await(ParseMode.WORKSPACE, 100, missing = { missing }) }
        runCurrent()
        missing = 64
        otherMissing = 90
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(warmed.isCompleted)
        warmed.await()
        assertFalse(other.isCompleted, "one ready target must not release a different cold target")
        index.finish()
        other.await()
    }

    @Test
    fun `cancellation and replacement release an extended wait without cancelling the new index`(): Unit = runTest {
        val gate = ColdIndexGate()
        val old = gate.arm()
        var missing = 100
        val cancelled = async { gate.await(ParseMode.WORKSPACE, 100, missing = { missing }) }
        val replaced = async { gate.await(ParseMode.WORKSPACE, 100, missing = { missing }) }
        runCurrent()
        missing = 90
        advanceTimeBy(10_000)
        runCurrent()
        assertFalse(cancelled.isCompleted)
        cancelled.cancelAndJoin()
        val replacement = gate.arm()
        runCurrent()
        assertTrue(replaced.isCompleted)
        replaced.await()
        val next = async { gate.await(ParseMode.WORKSPACE, 100, missing = { 100 }) }
        runCurrent()
        old.finish()
        runCurrent()
        assertFalse(next.isCompleted)
        replacement.finish()
        runCurrent()
        assertTrue(next.isCompleted)
        next.await()
    }

    @Test
    fun `replacing an index releases old waiters without completing the replacement`(): Unit = runTest {
        val gate = ColdIndexGate()
        val old = gate.arm()
        val first = async { gate.await(ParseMode.WORKSPACE, 422, missing = { 100 }) }
        runCurrent()
        val replacement = gate.arm()
        runCurrent()
        assertTrue(first.isCompleted)
        val second = async { gate.await(ParseMode.WORKSPACE, 422, missing = { 100 }) }
        runCurrent()
        old.finish()
        runCurrent()
        assertFalse(second.isCompleted)
        replacement.finish()
        runCurrent()
        assertTrue(second.isCompleted)
    }
}
