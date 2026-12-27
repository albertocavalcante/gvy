// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.calculator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier

class ReflectionAccessTest {

    private class GetterBackedList(private val expressions: List<Any?>) {
        private var calls: Int = 0

        fun callCount(): Int = calls

        fun getExpressions(): List<Any?> {
            calls += 1

            return if (calls == 1) {
                expressions.toList()
            } else {
                buildList {
                    addAll(expressions)
                    add("unused")
                }
            }
        }
    }

    private class FieldOnlyList {
        @JvmField
        val expressions: List<Any?> = listOf("a", null, "b")
    }

    private class NotAList {
        private var calls: Int = 0

        fun getExpressions(): Any {
            calls += 1
            return if (calls == 1) 123 else 456
        }

        @JvmField
        val expressions: Any = "nope"
    }

    private class ConcurrentTarget(private val tag: String) {
        @Suppress("unused")
        fun getValue(): String = "ok-$tag"

        @Suppress("unused")
        @JvmField
        val label: String = "field-$tag"
    }

    private class FailingTarget {
        @Suppress("unused")
        fun failWithError(): String = throw AssertionError("fatal error")

        @Suppress("unused")
        fun failWithRuntime(): String = error("recoverable")
    }

    @Test
    fun `getListFromGetterOrField prefers getter list and filters nulls`() {
        val node = GetterBackedList(listOf(1, null, "x"))

        val result = ReflectionAccess.getListFromGetterOrField(node, "getExpressions", "expressions")

        assertEquals(listOf(1, "x"), result)
        assertEquals(1, node.callCount())
    }

    @Test
    fun `getListFromGetterOrField falls back to field list and filters nulls`() {
        val node = FieldOnlyList()

        val result = ReflectionAccess.getListFromGetterOrField(node, "getExpressions", "expressions")

        assertEquals(listOf("a", "b"), result)
    }

    @Test
    fun `getListFromGetterOrField returns null when neither getter nor field is a list`() {
        val node = NotAList()

        val result = ReflectionAccess.getListFromGetterOrField(node, "getExpressions", "expressions")

        assertNull(result)
    }

    @Test
    fun `getProperty returns null for empty property name`() {
        val node = FieldOnlyList()

        val result = ReflectionAccess.getProperty(node, "")

        assertNull(result)
    }

    @Test
    fun `invokeNoArg propagates Errors and returns null for runtime exceptions`() {
        val target = FailingTarget()

        assertThrows(AssertionError::class.java) {
            ReflectionAccess.invokeNoArg(target, "failWithError")
        }
        assertNull(ReflectionAccess.invokeNoArg(target, "failWithRuntime"))
    }

    @Test
    fun `per-class caches remain bounded when queried with many missing member names`() {
        val target = FieldOnlyList()
        ReflectionAccess.clearCacheForTest(FieldOnlyList::class.java)

        val probeCount = ReflectionAccess.MAX_ENTRIES_PER_CLASS + 50
        repeat(probeCount) { index ->
            assertNull(ReflectionAccess.invokeNoArg(target, "missingMethod$index"))
            assertNull(ReflectionAccess.getField(target, "missingField$index"))
        }

        val methodEntries = ReflectionAccess.cachedMethodCountForTest(FieldOnlyList::class.java)
        val fieldEntries = ReflectionAccess.cachedFieldCountForTest(FieldOnlyList::class.java)
        assertTrue(
            methodEntries <= ReflectionAccess.MAX_ENTRIES_PER_CLASS,
            "Method cache size $methodEntries exceeded ${ReflectionAccess.MAX_ENTRIES_PER_CLASS}",
        )
        assertTrue(
            fieldEntries <= ReflectionAccess.MAX_ENTRIES_PER_CLASS,
            "Field cache size $fieldEntries exceeded ${ReflectionAccess.MAX_ENTRIES_PER_CLASS}",
        )
        assertEquals(listOf("a", null, "b"), ReflectionAccess.getField(target, "expressions"))
    }

    @Test
    fun `getField returns null for module-encapsulated JDK fields without throwing`() {
        assertNull(ReflectionAccess.getField("hello", "value"))
    }

    @Test
    fun `invokeNoArg and getField never return null for valid members under concurrent cache misses`() {
        val target = ConcurrentTarget("v1")
        val threadCount = 8
        val errors = CopyOnWriteArrayList<String>()

        repeat(200) { round ->
            ReflectionAccess.clearCacheForTest(ConcurrentTarget::class.java)
            val barrier = CyclicBarrier(threadCount)
            val threads = List(threadCount) {
                Thread {
                    try {
                        barrier.await()
                        val methodResult = ReflectionAccess.invokeNoArg(target, "getValue")
                        if (methodResult != "ok-v1") {
                            errors.add("round=$round methodResult=$methodResult")
                        }
                        val fieldResult = ReflectionAccess.getField(target, "label")
                        if (fieldResult != "field-v1") {
                            errors.add("round=$round fieldResult=$fieldResult")
                        }
                    } catch (failure: Throwable) {
                        errors.add("round=$round threw=${failure::class.simpleName}:${failure.message}")
                    }
                }
            }
            threads.forEach(Thread::start)
            threads.forEach { it.join(5_000) }
            val stuck = threads.filter(Thread::isAlive)
            if (stuck.isNotEmpty()) {
                stuck.forEach(Thread::interrupt)
                stuck.forEach { it.join(1_000) }
                errors.add("round=$round stuckWorkers=${stuck.size}")
            }
        }

        assertTrue(errors.isEmpty(), "Observed concurrent lookup races: ${errors.take(10)}")
    }
}
