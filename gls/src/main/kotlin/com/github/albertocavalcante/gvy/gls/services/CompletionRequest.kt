// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.SnapshotSource
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider
import com.github.albertocavalcante.gvy.gls.providers.completion.ContextualCompletionRequest
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import java.net.URI

/** Capture before dispatch. Only an unchanged buffer can retry after startup publishes its model. */
internal class CompletionRequest(
    params: CompletionParams,
    private val documents: DocumentProvider,
    private val service: GroovyCompilationService,
) {
    private val line = params.position.line
    private val character = params.position.character
    private val original = URI.create(params.textDocument.uri).let { requested ->
        // Some clients append /Jenkinsfile to a workspace URI that already ends in a slash.
        val localFile = requested.scheme.equals("file", ignoreCase = true) && requested.authority == null
        val uri = if (localFile && documents.getSnapshot(requested) == null &&
            ".." !in requested.rawPath.orEmpty().split('/')
        ) {
            requested.normalize().takeIf { documents.getSnapshot(it) != null } ?: requested
        } else {
            requested
        }
        service.captureSnapshotSource(uri)
    }

    // An edit between capture and dispatch must compare against the original buffer.
    private val snapshot = if (documents === service.documents) {
        original.buffer?.snapshot
    } else {
        documents.getSnapshot(original.uri)
    }

    suspend fun items(semantics: GroovySemantics): List<CompletionItem> {
        val items = attempt(original, semantics)
        if (items != null) return items
        val fresh = service.startupReplacement(original)
        return fresh?.let { attempt(it, semantics) } ?: fallback()
    }

    /** During typing, only context-free suggestions survive an edit to the same open buffer. */
    private suspend fun fallback(): List<CompletionItem> {
        currentCoroutineContext().ensureActive()
        val current = documents.getBuffer(original.uri) ?: return emptyList()
        return if (current.incarnation === original.buffer?.incarnation && current.snapshot !== snapshot) {
            CompletionProvider.getBasicCompletions()
        } else {
            emptyList()
        }
    }

    private suspend fun attempt(source: SnapshotSource, semantics: GroovySemantics): List<CompletionItem>? {
        currentCoroutineContext().ensureActive()
        if (!source.isCurrent() || documents.getSnapshot(source.uri) !== snapshot) return null
        val items = try {
            CompletionProvider.getContextualCompletions(
                ContextualCompletionRequest(
                    uri = source.uri.toString(),
                    line = line,
                    character = character,
                    compilationService = service,
                    semantics = semantics,
                    content = snapshot?.content.orEmpty(),
                ),
            )
        } catch (error: ResponseErrorException) {
            if (error.responseError.code != ResponseErrorCode.ContentModified.value) throw error
            return null
        }
        currentCoroutineContext().ensureActive()
        return items.takeIf { source.isCurrent() && documents.getSnapshot(source.uri) === snapshot }
    }
}
