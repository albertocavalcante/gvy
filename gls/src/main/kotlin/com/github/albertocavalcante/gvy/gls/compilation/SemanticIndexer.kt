package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.semantics.db.ImplementationFacts
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocument
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentBuilder
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ModuleNode
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** SHA-256 of [content], the key that says two compiles saw the same text. */
internal fun contentHash(content: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.toByteArray()))

/**
 * The one owner of the workspace semantic index: every compile that yields a module AST for a file
 * reports it here, and cache invalidation and deletes remove entries here.
 *
 * Each file keeps the content hash and the compile phase its document was built at, so:
 * - a document built from different content replaces the stored one (stale is worse than degraded);
 * - for the same content, only a document from a later phase replaces it: a degraded parse never
 *   displaces a resolved one, and which of two compiles of the same text lands first does not matter;
 * - a document from disk never replaces the one built from an open editor buffer ([isOpen]).
 */
class SemanticIndexer(
    private val index: WorkspaceSymbolIndex,
    private val isOpen: (URI) -> Boolean = { false },
    private val build: (ModuleNode, URI) -> SemanticDocument = { ast, uri ->
        SemanticDocumentBuilder(ast, uri).build()
    },
) {
    private class Entry(val contentHash: String, val phase: Int, val context: Any?)

    internal class PreparedFacts(val document: SemanticDocument, val implementations: ImplementationFacts.Snapshot)

    /** Null facts mean that an existing phase or an authoritative open buffer already wins. */
    internal class PreparedSemantic(
        val uri: URI,
        val content: String,
        val contentHash: String,
        val phase: Int,
        val facts: Result<PreparedFacts>?,
        val context: Any?,
    )

    private class State(val previouslyIndexed: Boolean = false) {
        @Volatile var entry: Entry? = null
        var publications = 0
    }

    internal class Publication(val uri: URI, val identity: Any, private val finish: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean()
        val isClosed: Boolean get() = closed.get()

        override fun close() {
            if (closed.compareAndSet(false, true)) finish()
        }
    }

    private val logger = KotlinLogging.logger {}
    private val entries = ConcurrentHashMap<URI, State>()

    /** Acquire before reading/enqueueing source. Removal invalidates every outstanding publication. */
    internal fun begin(uri: URI): Publication {
        val state = checkNotNull(
            entries.compute(uri) { _, existing ->
                (existing ?: State()).also { it.publications++ }
            },
        )
        return Publication(uri, state) {
            entries.computeIfPresent(uri) { _, current ->
                if (current === state) {
                    current.publications--
                    current.takeUnless { it.publications == 0 && it.entry == null && !it.previouslyIndexed }
                } else {
                    current
                }
            }
        }
    }

    /**
     * Stores the semantic document of [ast], compiled from [content] to [phase] (the phase the compile
     * reached; [fromBuffer]: the text of an editor buffer rather than the file on disk).
     */
    fun update(uri: URI, content: String, ast: ModuleNode, phase: Int, fromBuffer: Boolean = true) {
        begin(uri).use { publish(it, content, ast, phase, fromBuffer) }
    }

    internal fun publish(
        publication: Publication,
        content: String,
        ast: ModuleNode,
        phase: Int,
        fromBuffer: Boolean = true,
    ) {
        val prepared = prepare(publication.uri, content, ast, phase, fromBuffer)
        publishPrepared(publication, prepared)?.let { failure ->
            logger.warn(failure) { "Failed to build semantic document for ${publication.uri}; dropped its stale one" }
        }
    }

    /** Performs builders and document observations before taking any publication or map lock. */
    internal fun prepare(
        uri: URI,
        content: String,
        ast: ModuleNode,
        phase: Int,
        fromBuffer: Boolean = true,
        context: Any? = null,
    ): PreparedSemantic {
        val hash = contentHash(content)
        val existing = entries[uri]?.entry
        if ((!fromBuffer && isOpen(uri)) ||
            (existing != null && existing.contentHash == hash && existing.phase >= phase && existing.context == context)
        ) {
            return PreparedSemantic(uri, content, hash, phase, null, context)
        }
        val facts = captureFailure { PreparedFacts(build(ast, uri), ImplementationFacts.build(ast)) }
        // A callback may have opened a buffer while building; disk facts cannot displace it.
        return PreparedSemantic(uri, content, hash, phase, facts.takeUnless { !fromBuffer && isOpen(uri) }, context)
    }

    /** Only short storage decisions; the caller reports a returned failure after releasing its authority locks. */
    internal fun publishPrepared(publication: Publication, prepared: PreparedSemantic): Throwable? {
        require(publication.uri == prepared.uri)
        val facts = prepared.facts ?: return null
        var failure: Throwable? = null
        val uri = publication.uri
        entries.computeIfPresent(uri) { _, state ->
            val existing = state.entry
            var keepRefreshEligibility = false
            state.entry = when {
                state !== publication.identity || publication.isClosed -> return@computeIfPresent state
                existing != null && existing.contentHash == prepared.contentHash && existing.phase >= prepared.phase &&
                    existing.context == prepared.context ->
                    existing
                else -> {
                    val stored = facts.fold(
                        onSuccess = { built ->
                            captureFailure {
                                index.updateDocument(uri, built.document, prepared.content, built.implementations)
                                Entry(prepared.contentHash, prepared.phase, prepared.context)
                            }
                        },
                        onFailure = { cause -> Result.failure<Entry>(cause) },
                    )
                    if (stored.isFailure) {
                        failure = stored.exceptionOrNull()
                        index.removeDocument(uri)
                        keepRefreshEligibility = existing != null || state.previouslyIndexed
                    }
                    stored.getOrNull()
                }
            }
            if (keepRefreshEligibility) State(previouslyIndexed = true) else state
        }
        return failure
    }

    @Suppress("TooGenericExceptionCaught") // Builders/storage may fail; preserve exceptions as data, propagate errors.
    private fun <T> captureFailure(action: () -> T): Result<T> = try {
        Result.success(action())
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    /** Whether [uri] follows an open editor buffer, which a document from disk must not replace. */
    fun followsBuffer(uri: URI): Boolean = isOpen(uri)

    /** Whether a document is stored for [uri]. */
    operator fun contains(uri: URI): Boolean = entries[uri]?.entry != null

    /** Whether the stored document was built from exactly [content]. */
    fun isCurrent(uri: URI, content: String): Boolean = entries[uri]?.entry?.contentHash == contentHash(content)

    internal fun isCurrent(uri: URI, context: PublicationContextKey): Boolean =
        entries[uri]?.entry?.let { it.contentHash == context.sourceHash && it.context == context } == true

    /** A partial recovery writer cannot leave older-context semantic facts visible as current. */
    internal fun retireIncompatible(uri: URI, context: PublicationContextKey) {
        entries.computeIfPresent(uri) { _, state ->
            if (state.entry == null || state.entry?.let {
                    it.contentHash == context.sourceHash && it.context == context
                } == true
            ) {
                state
            } else {
                index.removeDocument(uri)
                // Invalidate old tokens without losing lazy refresh eligibility for a known document.
                State(previouslyIndexed = true)
            }
        }
    }

    /** Retire facts after a known-source failure; only an already indexed URI remains eligible. */
    internal fun retire(uri: URI) {
        entries.computeIfPresent(uri) { _, state ->
            index.removeDocument(uri)
            if (state.entry != null || state.previouslyIndexed) State(previouslyIndexed = true) else null
        }
    }

    /** Compact eligibility survives fact retirement, and leaves through explicit remove/clear. */
    internal fun wasIndexed(uri: URI): Boolean =
        entries[uri]?.let { it.entry != null || it.previouslyIndexed } == true

    fun remove(uri: URI) {
        entries.compute(uri) { _, _ ->
            index.removeDocument(uri)
            null
        }
    }

    fun clear() {
        entries.keys.toList().forEach(::remove)
    }
}
