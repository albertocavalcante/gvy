package com.github.albertocavalcante.gvy.gls.services

import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** Text and the client's version captured from the same buffer state. Null means unversioned input. */
data class DocumentSnapshot(val content: String, val version: Int?)

/** Identity of one open/close lifecycle; accepted edits retain it. */
internal class DocumentIncarnation

/** One coherent editor-input observation, including closed-buffer transitions. */
internal class CompilerDocumentState(
    val target: DocumentSnapshot?,
    val openSources: Map<URI, String>,
    internal val revision: Long,
)

class DocumentProvider {
    private class OpenDocument(
        val snapshot: DocumentSnapshot,
        val incarnation: DocumentIncarnation = DocumentIncarnation(),
    )

    private val documents = ConcurrentHashMap<URI, OpenDocument>()
    private val lifecycleLock = Any()
    private var revision = 0L

    internal fun captureCompilerState(uri: URI): CompilerDocumentState = synchronized(lifecycleLock) {
        CompilerDocumentState(documents[uri]?.snapshot, snapshot(), revision)
    }

    internal fun withCurrentCompilerState(captured: CompilerDocumentState, action: () -> Unit): Boolean =
        withCurrentRevision(captured.revision, action)

    internal fun withCurrentRevision(captured: Long, action: () -> Unit): Boolean =
        synchronized(lifecycleLock) {
            if (revision != captured) false else {
                action()
                true
            }
        }

    fun get(uri: URI): String? = documents[uri]?.snapshot?.content

    fun getSnapshot(uri: URI): DocumentSnapshot? = documents[uri]?.snapshot

    internal fun getIncarnation(uri: URI): DocumentIncarnation? = documents[uri]?.incarnation

    /** Replace an unversioned buffer, retaining the existing API for internal callers. */
    fun put(uri: URI, content: String) {
        synchronized(lifecycleLock) {
            documents[uri] = OpenDocument(DocumentSnapshot(content, null))
            revision++
        }
    }

    /** Open a buffer. A new open/close lifecycle may restart the client's version sequence. */
    fun put(uri: URI, content: String, version: Int) {
        synchronized(lifecycleLock) {
            documents[uri] = OpenDocument(DocumentSnapshot(content, version))
            revision++
        }
    }

    /**
     * Accept a newer full-sync state only for an existing buffer. Null [content] means no text change.
     * Returns the accepted state, or null for a closed buffer or an obsolete/duplicate version.
     */
    fun update(uri: URI, content: String?, version: Int): DocumentSnapshot? = synchronized(lifecycleLock) {
        val current = documents[uri] ?: return@synchronized null
        if (current.snapshot.version != null && version <= current.snapshot.version) {
            null
        } else {
            DocumentSnapshot(content ?: current.snapshot.content, version).also {
                documents[uri] = OpenDocument(it, current.incarnation)
                revision++
            }
        }
    }

    fun remove(uri: URI) {
        synchronized(lifecycleLock) {
            if (documents.remove(uri) != null) revision++
        }
    }

    /**
     * Linearize a short, non-suspending publication against document mutations. Identity matters:
     * a reopened buffer may have exactly the same text and version as the captured state.
     * Resolve external collaborators before entering this boundary.
     */
    internal fun withCurrentSnapshot(uri: URI, captured: DocumentSnapshot, action: () -> Unit): Boolean =
        synchronized(lifecycleLock) {
            if (documents[uri]?.snapshot !== captured) {
                false
            } else {
                action()
                true
            }
        }

    /** Remove and clear only the incarnation targeted by a close, without clearing a reentrant reopen. */
    internal fun removeIfCurrent(uri: URI, captured: DocumentIncarnation, afterRemove: () -> Unit): Boolean =
        synchronized(lifecycleLock) {
            if (documents[uri]?.incarnation !== captured) {
                false
            } else {
                documents.remove(uri)
                revision++
                afterRemove()
                true
            }
        }

    fun snapshot(): Map<URI, String> = documents.mapValues { it.value.snapshot.content }

    fun getAllUris(): Set<URI> = documents.keys.toSet()
}
