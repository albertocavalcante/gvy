// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.typedefinition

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
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TypeDefinitionParams
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** Type definition through the language server, with the wiring the real server uses. */
class ServerTypeDefinitionTest {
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
        // A file naming a class of another file may not compile cleanly; its AST is still cached.
        compilation.compile(uri, text)
    }

    @Test
    fun `typeDefinition finds a type declared in another workspace file`() {
        val use =
            "package shop\nclass Use {\n    void run() {\n        Order typed = null\n        println typed\n    }\n}"
        open("Order.groovy", "package shop\nclass Order { }")
        open("Use.groovy", use)

        val params = TypeDefinitionParams(
            TextDocumentIdentifier("file:///Use.groovy"),
            Position(3, use.lines()[3].indexOf("typed") + 1),
        )
        val locations = service.typeDefinition(params).get(WAIT_SECONDS, TimeUnit.SECONDS).left

        assertEquals(listOf("file:///Order.groovy"), locations.map { it.uri })
        assertEquals(listOf(1), locations.map { it.range.start.line })
    }

    private companion object {
        const val WAIT_SECONDS = 60L
    }
}
