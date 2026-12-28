// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ScenarioShardTest {
    @Test
    fun `parse returns ALL for null or blank and parses index over count`() {
        assertEquals(ScenarioShard.ALL, ScenarioShard.parse(null))
        assertEquals(ScenarioShard.ALL, ScenarioShard.parse("  "))
        assertEquals(ScenarioShard(1, 3), ScenarioShard.parse("1/3"))
        assertThrows<IllegalArgumentException> { ScenarioShard.parse("3/3") }
        assertThrows<IllegalArgumentException> { ScenarioShard.parse("bad") }
    }

    @Test
    fun `resolve prefers explicit Gradle property over Bazel env vars`(@TempDir tempDir: Path) {
        val statusFile = tempDir.resolve("status")
        val resolved = ScenarioShard.resolve(
            propertyValue = "2/3",
            env = mapOf(
                "TEST_SHARD_INDEX" to "0",
                "TEST_TOTAL_SHARDS" to "4",
                "TEST_SHARD_STATUS_FILE" to statusFile.toString(),
            ),
        )
        assertEquals(ScenarioShard(2, 3), resolved)
        assertEquals(false, Files.exists(statusFile))
    }

    @Test
    fun `resolve reads Bazel sharding env and creates TEST_SHARD_STATUS_FILE`(@TempDir tempDir: Path) {
        val statusFile = tempDir.resolve("nested/shard.status")
        val resolved = ScenarioShard.resolve(
            propertyValue = null,
            env = mapOf(
                "TEST_SHARD_INDEX" to "2",
                "TEST_TOTAL_SHARDS" to "4",
                "TEST_SHARD_STATUS_FILE" to statusFile.toString(),
            ),
        )
        assertEquals(ScenarioShard(2, 4), resolved)
        assertTrue(Files.isRegularFile(statusFile))
    }

    @Test
    fun `slice partitions items evenly and disjointly across shards`() {
        val items = (0 until 118).map { "scenario-%03d".format(it) }
        for (shardCount in listOf(3, 4)) {
            val slices = (0 until shardCount).map { idx -> ScenarioShard(idx, shardCount).slice(items) }
            val sizes = slices.map { it.size }
            assertTrue(sizes.max() - sizes.min() <= 1, "Expected balanced sizes for $shardCount shards: $sizes")
            val combined = slices.flatten()
            assertEquals(items.size, combined.size)
            assertEquals(items.toSet(), combined.toSet())
        }
    }
}
