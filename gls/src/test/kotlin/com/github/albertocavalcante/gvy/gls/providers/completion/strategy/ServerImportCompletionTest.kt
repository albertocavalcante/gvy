// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion.strategy

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentService
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentServiceOptions
import com.github.albertocavalcante.gvy.source.DocumentVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** Import completion through the language server, with the wiring the real server uses. */
class ServerImportCompletionTest {
    private val documents = DocumentProvider()
    private val compilation = GroovyCompilationService(documentProvider = documents)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val service = GroovyTextDocumentService(
        scope,
        compilation,
        GroovyTextDocumentServiceOptions(documentProvider = documents),
    )

    @AfterEach
    fun close() {
        scope.cancel()
        compilation.shutdown()
    }

    private fun open(name: String, text: String) = runBlocking {
        val uri = URI.create("file:///$name")
        compilation.onDocumentOpened(uri)
        documents.put(uri, text, DocumentVersion.of(1))
        compilation.compile(uri, text)
    }

    @Test
    fun `completion in an import offers the packages and classes of the workspace`() {
        open("Animal.groovy", "package demo\nclass Animal { }")
        open("Dog.groovy", "package demo\nclass Dog { }")
        open("Tags.groovy", "package demo.util\nclass Tags { }")
        open("Use.groovy", "import demo.\n\nclass Use { }")

        val params = CompletionParams(TextDocumentIdentifier("file:///Use.groovy"), Position(0, "import demo.".length))
        val labels = service.completion(params).get(WAIT_SECONDS, TimeUnit.SECONDS).left.map { it.label }

        assertEquals(listOf("demo.Animal", "demo.Dog", "demo.util"), labels.sorted())
    }

    private companion object {
        const val WAIT_SECONDS = 60L
    }
}
