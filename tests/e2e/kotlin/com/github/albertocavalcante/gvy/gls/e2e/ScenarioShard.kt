// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import java.nio.file.Files
import java.nio.file.Path

/**
 * One of [count] disjoint slices of the scenarios so CI can run the suite across parallel shards.
 *
 * Supports both Gradle's `-Dgroovy.lsp.e2e.shard=<index>/<count>` property and Bazel's native
 * `TEST_SHARD_INDEX` / `TEST_TOTAL_SHARDS` / `TEST_SHARD_STATUS_FILE` sharding protocol.
 */
data class ScenarioShard(val index: Int, val count: Int) {
    init {
        require(count >= 1 && index in 0 until count) { "Invalid shard $index/$count" }
    }

    fun includes(scenarioName: String): Boolean = Math.floorMod(scenarioName.hashCode(), count) == index

    /** Balanced round-robin slice over a deterministically ordered list of items. */
    fun <T> slice(items: List<T>): List<T> = items.filterIndexed { itemIndex, _ -> itemIndex % count == index }

    companion object {
        val ALL = ScenarioShard(0, 1)

        /** Parses `<index>/<count>`; blank means [ALL]. */
        fun parse(value: String?): ScenarioShard {
            if (value.isNullOrBlank()) return ALL
            val parts = value.split('/')
            require(parts.size == 2) { "Expected groovy.lsp.e2e.shard=<index>/<count>, got '$value'" }
            return ScenarioShard(parts[0].trim().toInt(), parts[1].trim().toInt())
        }

        /**
         * Resolves sharding from explicit system property first, falling back to Bazel's native
         * test sharding environment variables and touching `TEST_SHARD_STATUS_FILE` when present.
         */
        fun resolve(propertyValue: String?, env: Map<String, String> = System.getenv()): ScenarioShard {
            if (!propertyValue.isNullOrBlank()) {
                return parse(propertyValue)
            }
            val totalShardsRaw = env["TEST_TOTAL_SHARDS"]?.trim()
            if (totalShardsRaw.isNullOrBlank()) {
                return ALL
            }
            val totalShards = totalShardsRaw.toInt()
            val shardIndex = env["TEST_SHARD_INDEX"]?.trim()?.ifEmpty { null }?.toInt() ?: 0
            val shard = ScenarioShard(shardIndex, totalShards)
            val statusFile = env["TEST_SHARD_STATUS_FILE"]?.trim()
            if (!statusFile.isNullOrBlank()) {
                val statusPath = Path.of(statusFile)
                statusPath.parent?.let(Files::createDirectories)
                Files.writeString(statusPath, "")
            }
            return shard
        }
    }
}
