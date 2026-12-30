// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.diagnostics

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.gvy.source.AnalysisGeneration
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.services.LanguageClient
import java.net.URI

internal data class PendingPublication(
    val recipient: LanguageClient,
    val uri: URI,
    val params: PublishDiagnosticsParams,
    val sequence: Long,
    val expectedSnapshot: DocumentSnapshot? = null,
    val expectedGeneration: AnalysisGeneration? = null,
    val clearSequenceAfterDelivery: Boolean = false,
)

/**
 * Sequences diagnostic publications per URI and delivers them to the LSP client without holding
 * [DocumentProvider]'s lifecycle lock or [DiagnosticsOrchestrator]'s state lock.
 *
 * Lock order is strictly acyclic:
 * - State updates: `documentProvider.lifecycleLock` -> `publicationLock` (never acquires delivery locks)
 * - Delivery: `deliveryLockFor(uri)` -> `publicationLock` (brief freshness check, released before IPC)
 *
 * Because delivery locks are never acquired during state updates, a slow or blocked
 * `client.publishDiagnostics(...)` never stalls `didChange`, `didClose`, or job cancellation.
 */
internal class DiagnosticsDeliveryGate(
    private val publicationLock: Any,
    private val documentProvider: DocumentProvider,
    private val currentGeneration: () -> AnalysisGeneration,
) {
    private data class SequenceEntry(val sequence: Long, val isClear: Boolean)

    private var nextSequence = 0L
    private val latestSequences = HashMap<URI, SequenceEntry>()
    private val deliveryLocks = Array(DELIVERY_LOCK_STRIPES) { Any() }

    /** Caller must hold [publicationLock]. */
    fun recordSequence(uri: URI, isClear: Boolean = false): Long {
        val seq = ++nextSequence
        latestSequences[uri] = SequenceEntry(seq, isClear)
        return seq
    }

    /** Caller must hold [publicationLock]. Invalidates any undelivered publication for [uri]. */
    fun invalidateUri(uri: URI) {
        latestSequences[uri] = SequenceEntry(++nextSequence, isClear = false)
    }

    /** Caller must hold [publicationLock]. Removes tracking for a closed [uri], invalidating earlier sequences. */
    fun clearUri(uri: URI) {
        ++nextSequence
        latestSequences.remove(uri)
    }

    /** Caller must hold [publicationLock]. Invalidates non-clear undelivered publications for tracked URIs. */
    fun invalidateAll() {
        val seq = ++nextSequence
        latestSequences.entries.forEach { entry ->
            if (!entry.value.isClear) {
                entry.setValue(SequenceEntry(seq, isClear = false))
            }
        }
    }

    /** Delivers [publications] outside lifecycle and publication locks, skipping superseded entries. */
    fun deliverAll(publications: List<PendingPublication>) {
        publications.forEach(::deliver)
    }

    /** Delivers a single [publication] outside lifecycle and publication locks, skipping if superseded. */
    fun deliver(publication: PendingPublication) {
        val lock = deliveryLocks[(publication.uri.hashCode() and Int.MAX_VALUE) % deliveryLocks.size]
        synchronized(lock) {
            if (!isCurrent(publication)) return
            try {
                publication.recipient.publishDiagnostics(publication.params)
            } finally {
                clearSequenceIfRequested(publication)
            }
        }
    }

    /**
     * Serializes an auxiliary per-URI client notification (such as `documentAnalysis`) on the URI's
     * delivery lock without holding [DocumentProvider]'s lifecycle lock or [publicationLock] during IPC.
     */
    fun deliverWhenCurrent(uri: URI, expectedSnapshot: DocumentSnapshot, isCurrent: () -> Boolean, send: () -> Unit) {
        val lock = deliveryLocks[(uri.hashCode() and Int.MAX_VALUE) % deliveryLocks.size]
        synchronized(lock) {
            if (documentProvider.getSnapshot(uri) !== expectedSnapshot) return
            val stillCurrent = synchronized(publicationLock) { isCurrent() }
            if (!stillCurrent) return
            send()
        }
    }

    private fun isCurrent(publication: PendingPublication): Boolean {
        val expectedSnapshot = publication.expectedSnapshot
        if (expectedSnapshot != null && documentProvider.getSnapshot(publication.uri) !== expectedSnapshot) {
            return false
        }
        return synchronized(publicationLock) {
            val generationOk = publication.expectedGeneration == null ||
                currentGeneration() == publication.expectedGeneration
            generationOk && latestSequences[publication.uri]?.sequence == publication.sequence
        }
    }

    private fun clearSequenceIfRequested(publication: PendingPublication) {
        if (!publication.clearSequenceAfterDelivery) return
        synchronized(publicationLock) {
            if (latestSequences[publication.uri]?.sequence == publication.sequence) {
                latestSequences.remove(publication.uri)
            }
        }
    }

    private companion object {
        const val DELIVERY_LOCK_STRIPES = 64
    }
}
