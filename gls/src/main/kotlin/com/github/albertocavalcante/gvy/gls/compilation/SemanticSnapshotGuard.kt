package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.semantics.db.ImplementationDocument
import java.net.URI

/** Serializes invalidation with snapshot capture; no lock is held while compiling or querying. */
internal class SemanticSnapshotGuard(
    private val guard: ArtifactPublicationGuard = ArtifactPublicationGuard(),
    private val readSnapshot: () -> Map<URI, ImplementationDocument>,
) {
    class Generation

    private var generation = Generation()

    fun begin(): Generation = guard.transaction { generation }

    fun capture(expected: Generation): Map<URI, ImplementationDocument>? = guard.transaction {
        if (generation === expected) readSnapshot() else null
    }

    fun invalidate(action: () -> Unit) = guard.transaction {
        // Change even if invalidation fails: an acquisition must not accept partially invalidated state.
        generation = Generation()
        action()
    }
}
