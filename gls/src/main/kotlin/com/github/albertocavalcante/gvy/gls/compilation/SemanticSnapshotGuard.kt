// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.semantics.db.ImplementationQuery

/** Serializes invalidation with snapshot capture; no lock is held while compiling or querying. */
internal class SemanticSnapshotGuard(private val readSnapshot: () -> ImplementationQuery.Index) {
    class Generation

    private val monitor = Any()
    private var generation = Generation()

    fun begin(): Generation = synchronized(monitor) { generation }

    fun capture(expected: Generation): ImplementationQuery.Index? = synchronized(monitor) {
        if (generation === expected) readSnapshot() else null
    }

    fun invalidate(action: () -> Unit) = synchronized(monitor) {
        // Change even if invalidation fails: an acquisition must not accept partially invalidated state.
        generation = Generation()
        action()
    }
}
