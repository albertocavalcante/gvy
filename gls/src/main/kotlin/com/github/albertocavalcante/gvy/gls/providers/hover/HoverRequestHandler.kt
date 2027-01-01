// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.CompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderProfile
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

/** Acquires current source before querying hover and rejects results for changed buffers. */
internal class HoverRequestHandler(
    private val compilation: GroovyCompilationService,
    private val documents: DocumentProvider,
) {
    /** The hover at the position, or null when there is nothing to show there: the protocol's "no hover". */
    suspend fun getHover(
        params: HoverParams,
        renderProfile: HoverRenderProfile = HoverRenderProfile.STANDARD_MARKDOWN,
    ): Hover? {
        currentCoroutineContext().ensureActive()
        val uri = URI.create(params.textDocument.uri)
        val input = documents.getSnapshot(uri)
        return withSnapshot(uri, input) { compiled -> renderHover(uri, input, compiled, params, renderProfile) }
    }

    private suspend fun renderHover(
        uri: URI,
        input: DocumentSnapshot?,
        compiled: CompiledDocumentSnapshot,
        params: HoverParams,
        renderProfile: HoverRenderProfile,
    ): Hover? {
        if (input != null && compiled.sourceText != input.content) throw contentModified(uri)
        val provider = compilation.createHoverProvider()
        val result = provider.provideHover(params.textDocument.uri, params.position, compiled, renderProfile)
        currentCoroutineContext().ensureActive()
        requireUnchanged(uri, input)
        return result?.takeIf { it.hasContent() }
    }

    private suspend fun withSnapshot(
        uri: URI,
        input: DocumentSnapshot?,
        render: suspend (CompiledDocumentSnapshot) -> Hover?,
    ): Hover? {
        val acquired = try {
            compilation.ensureCompiled(uri)
        } catch (error: ResponseErrorException) {
            currentCoroutineContext().ensureActive()
            if (error.responseError.code != ResponseErrorCode.ContentModified.value || input == null) throw error
            requireUnchanged(uri, input)
            return withCaptured(uri, input, render)
        }
        currentCoroutineContext().ensureActive()
        requireUnchanged(uri, input)
        if (hasNoCurrentAst(uri, input, acquired)) return null

        val cached = compilation.getCompiledSnapshot(uri)
        return when {
            cached != null -> render(cached)
            input != null -> withCaptured(uri, input, render)
            else -> null
        }
    }

    /** Keep a transient parse alive through rendering and close it on every exit. */
    private suspend fun withCaptured(
        uri: URI,
        input: DocumentSnapshot,
        render: suspend (CompiledDocumentSnapshot) -> Hover?,
    ): Hover? {
        val ownership = compilation.compilationCacheService.ownership
        val ticket = ownership.begin(uri)
        val buffers = documents.snapshotIdentities()
        val parsed = failingAsInternalError("compiling $uri for hover") {
            compilation.compileTransient(uri, input.content)
        }
        return parsed.compilationUnit.classLoader.use {
            currentCoroutineContext().ensureActive()
            requireUnchanged(uri, input)
            if (!ownership.inputsCurrent(ticket)) throw contentModified(uri)
            val result = if (parsed.ast == null) null else render(CompiledDocumentSnapshot(input.content, parsed))
            // Debounced didChange can replace a companion snapshot without retiring its compiler ticket.
            val current = documents.snapshotIdentities()
            if (current.size != buffers.size || buffers.any { (key, value) -> current[key] !== value } ||
                !ownership.inputsCurrent(ticket)
            ) {
                throw contentModified(uri)
            }
            result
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

/** A provider with nothing to show answers null; empty content still must not open an empty popup. */
private fun Hover.hasContent(): Boolean {
    val contents = contents ?: return false
    return if (contents.isRight) {
        !contents.right?.value.isNullOrBlank()
    } else {
        contents.left.orEmpty().any { part -> !(if (part.isLeft) part.left else part.right?.value).isNullOrBlank() }
    }
}
