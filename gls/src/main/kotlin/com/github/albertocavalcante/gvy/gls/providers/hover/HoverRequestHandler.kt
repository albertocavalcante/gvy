// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.CompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.gvy.gls.utils.failingAsInternalError
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import java.net.URI

/** Acquires current source before querying an engine and rejects results for changed buffers. */
internal class HoverRequestHandler(
    private val compilation: GroovyCompilationService,
    private val documents: DocumentProvider,
) {
    /** The hover at the position, or null when there is nothing to show there: the protocol's "no hover". */
    suspend fun getHover(params: HoverParams): Hover? {
        currentCoroutineContext().ensureActive()
        val uri = URI.create(params.textDocument.uri)
        val input = documents.getSnapshot(uri)
        val compiled = acquireSnapshot(uri, input) ?: return null
        if (input != null && compiled.sourceText != input.content) throw contentModified(uri)

        val session = compilation.getHoverSession(uri, compiled)
        val result = session.features.hoverProvider.getHover(params)
        currentCoroutineContext().ensureActive()
        requireUnchanged(uri, input)
        return result?.takeIf { it.hasContent() }
    }

    private suspend fun acquireSnapshot(uri: URI, input: DocumentSnapshot?): CompiledDocumentSnapshot? {
        val acquired = compilation.ensureCompiled(uri)
        currentCoroutineContext().ensureActive()
        requireUnchanged(uri, input)
        if (hasNoCurrentAst(uri, input, acquired)) return null

        return compilation.getCompiledSnapshot(uri) ?: input?.let { snapshot ->
            // Startup retires compiles more than once (worker selection, then the workspace model), so a cache
            // entry written now can be gone again before it is read (#2457). Hover keeps the parse it compiled
            // for the captured buffer instead of rereading the cache; text without an AST still answers nothing.
            // The ticket is taken before the compile reads its model and worker: a change to either retires it,
            // and a parse of retired inputs is ContentModified rather than an answer from the old classpath.
            val ownership = compilation.compilationCacheService.ownership
            val ticket = ownership.begin(uri)
            val parsed = failingAsInternalError("compiling $uri for hover") {
                compilation.compileTransient(uri, snapshot.content)
            }
            currentCoroutineContext().ensureActive()
            requireUnchanged(uri, input)
            if (!ownership.isCurrent(ticket)) throw contentModified(uri)
            parsed.takeIf { it.ast != null }?.let { CompiledDocumentSnapshot(snapshot.content, it) }
        }
    }

    private fun hasNoCurrentAst(uri: URI, input: DocumentSnapshot?, result: CompilationResult?): Boolean {
        if (result == null || !result.parseCompleted || result.ast != null) return false
        if (input != null && result.sourceText != input.content) throw contentModified(uri)
        // A completed parse can leave the last successful AST cached. It cannot describe this incomplete text.
        return true
    }

    private fun requireUnchanged(uri: URI, input: DocumentSnapshot?) {
        // A reopened buffer can have equal text and version but belongs to a different lifecycle.
        if (documents.getSnapshot(uri) !== input) throw contentModified(uri)
    }

    private fun contentModified(uri: URI) = ResponseErrorException(
        ResponseError(ResponseErrorCode.ContentModified, "Document changed during hover: $uri", null),
    )
}

/** An engine with nothing to show answers null; one that answers empty content still must not open an empty popup. */
private fun Hover.hasContent(): Boolean {
    val contents = contents ?: return false
    return if (contents.isRight) {
        !contents.right?.value.isNullOrBlank()
    } else {
        contents.left.orEmpty().any { part -> !(if (part.isLeft) part.left else part.right?.value).isNullOrBlank() }
    }
}
