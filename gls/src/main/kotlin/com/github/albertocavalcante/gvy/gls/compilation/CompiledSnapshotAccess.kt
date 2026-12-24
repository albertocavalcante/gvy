package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.OpenBuffer
import java.net.URI

/** Captures existing buffer, cache and retirement authorities without introducing another generation. */
internal class CompiledSnapshotAccess(
    private val cache: CompilationCacheService,
    private val workspace: WorkspaceManager,
    private val documents: DocumentProvider?,
) {
    fun capture(uri: URI): CompiledDocumentSnapshot? {
        val ticket = cache.ownership.begin(uri)
        val fingerprint = workspace.fingerprintFor(uri)
        val buffer = documents?.getBuffer(uri)
        val (content, parsed) = cache.getCachedWithContent(uri, fingerprint) ?: return null
        if (buffer != null && buffer.snapshot.content != content) return null
        return CompiledDocumentSnapshot(content, parsed, buffer, fingerprint, ticket)
            .takeIf { isCurrent(uri, it) }
    }

    fun isCurrent(uri: URI, snapshot: CompiledDocumentSnapshot): Boolean {
        val ticket = snapshot.ownershipTicket ?: return false
        val fingerprint = snapshot.configurationFingerprint ?: return false
        if (ticket.uri != uri || !cache.ownership.isCurrent(ticket)) return false
        if (workspace.fingerprintFor(uri) != fingerprint) return false
        if (cache.getCached(uri, snapshot.sourceText, fingerprint) !== snapshot.parseResult) return false
        if (!sameBuffer(snapshot.buffer, documents?.getBuffer(uri))) return false
        return cache.ownership.isCurrent(ticket)
    }

    private fun sameBuffer(captured: OpenBuffer?, current: OpenBuffer?): Boolean = when {
        captured == null -> current == null
        current == null -> false
        else -> current.incarnation === captured.incarnation && current.snapshot === captured.snapshot
    }
}
