// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.repl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GroovyExecutorRobustnessTest {

    @Test
    fun `Groovy assert failure returns error ExecutionResult instead of throwing AssertionError`() {
        val executor = GroovyExecutor()

        val result = executor.execute("assert 1 == 2")

        assertFalse(result.isSuccess, "Failed Groovy assert must return an error ExecutionResult")
        assertTrue(result.errorType?.contains("AssertionError") == true, "Unexpected errorType: ${result.errorType}")
    }

    @Test
    fun `concurrent GroovyExecutor instances do not corrupt global System out and err`() {
        val originalOut = System.out
        val originalErr = System.err
        val first = GroovyExecutor()
        val second = GroovyExecutor()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit<List<ExecutionResult>> {
                start.await(5, TimeUnit.SECONDS)
                (1..20).map { i -> first.execute("println 'A-$i'; $i") }
            }
            val f2 = pool.submit<List<ExecutionResult>> {
                start.await(5, TimeUnit.SECONDS)
                (1..20).map { i -> second.execute("println 'B-$i'; $i") }
            }
            start.countDown()
            val results1 = f1.get(30, TimeUnit.SECONDS)
            val results2 = f2.get(30, TimeUnit.SECONDS)

            results1.forEachIndexed { idx, res ->
                assertTrue(res.isSuccess)
                assertEquals("A-${idx + 1}", res.stdout.trim())
            }
            results2.forEachIndexed { idx, res ->
                assertTrue(res.isSuccess)
                assertEquals("B-${idx + 1}", res.stdout.trim())
            }
            assertSame(originalOut, System.out)
            assertSame(originalErr, System.err)
        } finally {
            pool.shutdownNow()
        }
    }
}
