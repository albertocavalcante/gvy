// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WorkspaceTraversalTest {
    @ParameterizedTest
    @ValueSource(ints = [50, 200, 500])
    fun `a fixed number of workers return results in input order`(count: Int): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val jobs = ConcurrentHashMap.newKeySet<Job>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            workspaceMap((0 until count).toList(), 2) { value ->
                jobs.add(currentCoroutineContext().job)
                if (running.incrementAndGet() == 2) started.complete(Unit)
                release.await()
                value * 2
            }
        }
        withTimeout(10_000) { started.await() }
        assertEquals(2, jobs.size, "only the fixed worker jobs should have been created")
        assertEquals(2, running.get(), "only two operations may start before the barrier")
        release.complete(Unit)

        assertEquals((0 until count).map { it * 2 }, withTimeout(10_000) { result.await() })
        assertEquals(2, jobs.size, "the rest must run in the same workers")
    }

    @Test
    fun `cancelling traversal stops workers before queued work begins`(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val entered = AtomicInteger()
        val work = async(start = CoroutineStart.UNDISPATCHED) {
            workspaceMap((0 until 500).toList(), 2) { value ->
                if (entered.incrementAndGet() == 2) started.complete(Unit)
                release.await()
                value
            }
        }
        withTimeout(10_000) { started.await() }
        work.cancelAndJoin()
        release.complete(Unit)

        assertEquals(2, entered.get())
    }

    @Test
    fun `worker failure propagates rather than returning a partial list`(): Unit = runBlocking {
        assertFailsWith<IllegalStateException> {
            workspaceMap((0 until 50).toList(), 2) { value ->
                check(value != 0) { "failed" }
                value
            }
        }
    }
}
