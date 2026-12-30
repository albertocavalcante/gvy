// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.common.cache.ThreadSafeLRUCache
import org.codenarc.ruleregistry.RuleRegistryHolder
import org.codenarc.ruleregistry.RuleRegistryInitializer
import org.codenarc.ruleset.RuleSet
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Bounded LRU cache of instantiated and configured CodeNarc [RuleSet] instances, keyed by SHA-256 content hashes of
 * the ruleset definition and sanitized properties text.
 *
 * Loading happens outside the cache write lock so concurrent misses on different configurations do not serialize each
 * other. Failed loads propagate without populating the cache.
 */
internal class CompiledRuleSetCache(maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive: $maxEntries" }
    }

    private data class Key(val rulesetHash: String, val propertiesHash: String)

    private val entries = ThreadSafeLRUCache<Key, RuleSet>(maxEntries)

    fun getOrLoad(rulesetContent: String, sanitizedProperties: String, loader: () -> RuleSet): RuleSet {
        val key = Key(
            rulesetHash = sha256Hex(rulesetContent),
            propertiesHash = if (sanitizedProperties.isEmpty()) "" else sha256Hex(sanitizedProperties),
        )
        entries.get(key)?.let { return it }
        val loaded = loader()
        entries.put(key, loaded)
        return loaded
    }

    fun size(): Int = entries.size()

    companion object {
        internal const val DEFAULT_MAX_ENTRIES = 64

        // NOTE: MessageDigest.getInstance("SHA-256") is relatively expensive; reuse per-thread instances.
        private val sha256Digest = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
        private val hexFormat = HexFormat.of()

        internal fun sha256Hex(text: String): String {
            val hashBytes = sha256Digest.get().digest(text.toByteArray(StandardCharsets.UTF_8))
            return hexFormat.formatHex(hashBytes)
        }

        internal fun ensureRuleRegistryInitialized() {
            synchronized(RuleRegistryHolder::class.java) {
                if (RuleRegistryHolder.getRuleRegistry() == null) {
                    RuleRegistryInitializer().initializeRuleRegistry()
                }
            }
        }
    }
}
