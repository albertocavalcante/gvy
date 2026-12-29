// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TypeLubInternalMappingsTest {

    @Test
    fun `KNOWN_FOR_RANK includes BigInteger and BigDecimal wrappers`() {
        val typeLubClass = TypeLub::class.java

        val rankBigInteger = readPrivateIntConstant(typeLubClass, "RANK_BIG_INTEGER")
        val rankBigDecimal = readPrivateIntConstant(typeLubClass, "RANK_BIG_DECIMAL")

        val knownForRankField = typeLubClass.getDeclaredField("KNOWN_FOR_RANK").apply { isAccessible = true }
        val receiver = TypeLub

        @Suppress("UNCHECKED_CAST")
        val map = knownForRankField.get(receiver) as Map<Int, SemanticType>

        val bigInteger = map[rankBigInteger] as? SemanticType.Known
        val bigDecimal = map[rankBigDecimal] as? SemanticType.Known

        assertNotNull(bigInteger)
        assertNotNull(bigDecimal)
        assertEquals("java.math.BigInteger", checkNotNull(bigInteger).fqn)
        assertEquals("java.math.BigDecimal", checkNotNull(bigDecimal).fqn)
    }

    @Test
    fun `PRECOMPUTED_ANCESTORS stays bounded regardless of unknown synthetic FQN lookups`() {
        val initialSize = getPrecomputedAncestors().size
        assertTrue(initialSize > 0)

        repeat(2_000) { index ->
            val synthetic = SemanticType.Known("test.synthetic.Type$index")
            assertEquals(TypeConstants.OBJECT, TypeLub.lub(synthetic, TypeConstants.STRING))
        }

        // Unknown FQNs must neither grow the precomputed map nor evict known JDK hierarchies.
        assertEquals(initialSize, getPrecomputedAncestors().size)
        assertEquals(
            SemanticType.Known("java.util.List"),
            TypeLub.lub(SemanticType.Known("java.util.ArrayList"), SemanticType.Known("java.util.LinkedList")),
        )
    }

    @Test
    fun `concurrent LUB lookups across known and unknown types succeed without corruption`() {
        val threadCount = 10
        val operationsPerThread = 200
        val executor = Executors.newFixedThreadPool(threadCount)
        val latch = CountDownLatch(threadCount)

        repeat(threadCount) { threadIndex ->
            executor.submit {
                try {
                    repeat(operationsPerThread) { opIndex ->
                        val synthetic = SemanticType.Known("test.concurrent.Thread${threadIndex}Type$opIndex")
                        assertEquals(TypeConstants.OBJECT, TypeLub.lub(synthetic, TypeConstants.STRING))
                        assertEquals(
                            SemanticType.Known("java.lang.Number"),
                            TypeLub.lub(
                                SemanticType.Known("java.lang.Integer"),
                                SemanticType.Known("java.math.BigInteger"),
                            ),
                        )
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        val completed = latch.await(30, TimeUnit.SECONDS)
        assertTrue(completed, "Concurrent operations should complete within timeout")

        executor.shutdown()
        assertTrue(
            executor.awaitTermination(5, TimeUnit.SECONDS),
            "Executor should terminate cleanly",
        )
    }

    private fun readPrivateIntConstant(clazz: Class<*>, name: String): Int {
        val field = clazz.getDeclaredField(name).apply { isAccessible = true }
        return field.get(TypeLub) as Int
    }

    @Suppress("UNCHECKED_CAST")
    private fun getPrecomputedAncestors(): Map<String, Set<String>> {
        val field = TypeLub::class.java.getDeclaredField("PRECOMPUTED_ANCESTORS").apply {
            isAccessible = true
        }
        return field.get(TypeLub) as Map<String, Set<String>>
    }
}
