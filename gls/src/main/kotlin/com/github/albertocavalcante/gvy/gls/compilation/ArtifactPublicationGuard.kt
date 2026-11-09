package com.github.albertocavalcante.gvy.gls.compilation

import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared serialization boundary for job registration, artifact publication and invalidation.
 * Callers prepare compiler inputs and derived facts before entering this boundary. When document
 * authority is required, the document lifecycle lock precedes this monitor.
 */
class ArtifactPublicationGuard {
    private class State {
        var revision: Any = Any()
        var invalidation: Any = Any()
        var ownerSequence = 0L
        var identity: Any? = null
        var leases = 0
        var published = false
    }

    internal class Publication internal constructor(
        val uri: URI,
        internal val global: Any,
        internal val state: Any,
        internal val invalidation: Any,
        internal val sequence: Long,
        internal var revision: Any,
        private val finish: () -> Unit,
    ) : AutoCloseable {
        private val closed = AtomicBoolean()
        internal var active = false
        internal val isClosed: Boolean get() = closed.get()

        override fun close() {
            if (closed.compareAndSet(false, true)) finish()
        }
    }

    private val monitor = Any()
    private var global: Any = Any()
    private var sequence = 0L
    private val states = mutableMapOf<URI, State>()

    /** Capture before reading source, resolving compiler inputs, or exposing queued work. */
    internal fun capture(uri: URI, sourceSequence: Long? = null): Publication = synchronized(monitor) {
        val state = states.getOrPut(uri) { State() }
        state.leases++
        val capturedSequence = ++sequence
        Publication(uri, global, state, state.invalidation, sourceSequence ?: capturedSequence, state.revision) {
            synchronized(monitor) {
                state.leases--
                discardUnused(uri, state)
            }
        }
    }

    /**
     * Activate only a selected, pending owner. The immutable identity must describe its actual
     * compiler inputs and source authority. Reused callers never activate their unused candidate.
     */
    internal fun activate(publication: Publication, identity: Any): Boolean = synchronized(monitor) {
        if (!matchesObservation(publication) || publication.isClosed) return@synchronized false
        val state = publication.state as State
        if (state.identity != identity) {
            if (publication.sequence < state.ownerSequence) return@synchronized false
            state.revision = Any()
            state.identity = identity
        }
        state.ownerSequence = maxOf(state.ownerSequence, publication.sequence)
        publication.revision = state.revision
        publication.active = true
        true
    }

    /** Only trusted, short storage mutations belong in [action]; no IO or lifecycle callbacks. */
    internal fun commit(
        publication: Publication,
        hasStoredFacts: Boolean = true,
        action: () -> Unit,
    ): Boolean = synchronized(monitor) {
        if (!publication.active || publication.isClosed || !matches(publication)) return@synchronized false
        action()
        (publication.state as State).published = hasStoredFacts
        true
    }

    /** A completed publication can still own stored facts after its work lease has closed. */
    internal fun ownsStoredFacts(publication: Publication): Boolean = synchronized(monitor) {
        publication.active && matches(publication)
    }

    internal fun isCurrent(publication: Publication): Boolean = synchronized(monitor) {
        !publication.isClosed && matchesObservation(publication)
    }

    /** An immutable source stamp remains meaningful after its observation lease is released. */
    internal fun isCurrentStamp(publication: Publication): Boolean = synchronized(monitor) {
        matchesObservation(publication)
    }

    /** Used for the registry decision and capability activation as one transaction. */
    internal fun <T> transaction(action: () -> T): T = synchronized(monitor, action)

    internal fun invalidate(uri: URI, action: () -> Unit) = synchronized(monitor) {
        val state = states[uri]
        state?.let {
            it.revision = Any()
            it.invalidation = Any()
            it.identity = null
            it.published = false
        }
        try {
            action()
        } finally {
            if (state != null) discardUnused(uri, state)
        }
    }

    internal fun clear(action: () -> Unit) = synchronized(monitor) {
        global = Any()
        states.values.forEach {
            it.revision = Any()
            it.invalidation = Any()
            it.identity = null
            it.published = false
        }
        try {
            action()
        } finally {
            states.entries.removeIf { it.value.leases == 0 }
        }
    }

    private fun matches(publication: Publication): Boolean {
        val state = states[publication.uri] ?: return false
        return matchesObservation(publication) && state.revision === publication.revision
    }

    private fun matchesObservation(publication: Publication): Boolean {
        val state = states[publication.uri] ?: return false
        return global === publication.global && state === publication.state &&
            state.invalidation === publication.invalidation
    }

    private fun discardUnused(uri: URI, state: State) {
        if (state.leases == 0 && !state.published && states[uri] === state) states.remove(uri)
    }
}
