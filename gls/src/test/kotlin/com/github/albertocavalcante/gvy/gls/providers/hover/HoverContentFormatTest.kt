// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.TestLanguageServerHandle
import com.github.albertocavalcante.gvy.gls.TestLanguageServerRunner
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverCapabilities
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.WorkspaceFolder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HoverContentFormatTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `hover respects plaintext-only contentFormat capability on Groovy source`(): Unit = runBlocking {
        withServer(contentFormats = listOf(MarkupKind.PLAINTEXT)) { handle ->
            val source = """
                class Greeter {
                    /** Greets the user by name. */
                    String greet(String name) {
                        return "Hello " + name
                    }
                }
            """.trimIndent()
            val uri = tempDir.resolve("Greeter.groovy").toUri().toString()
            val hover = assertNotNull(openAndHover(handle, uri, source, Position(2, 12)))

            val markup = assertNotNull(hover.contents.right)
            assertEquals(MarkupKind.PLAINTEXT, markup.kind, "Expected plaintext hover: ${markup.value}")
            assertTrue(markup.value.contains("greet"), "Expected method name in hover: ${markup.value}")
            assertTrue(markup.value.contains("Greets the user by name."), "Expected doc text: ${markup.value}")
            assertFalse(markup.value.contains("```"), "Plaintext hover must not contain code fences: ${markup.value}")
            assertFalse(markup.value.contains("**"), "Plaintext hover must not contain bold markers: ${markup.value}")
            assertFalse(markup.value.contains("<span"), "Plaintext hover must not contain span tags: ${markup.value}")
            assertFalse(markup.value.contains("---"), "Plaintext hover must not contain rules: ${markup.value}")
        }
    }

    @Test
    fun `hover honors LSP contentFormat preference order when plaintext precedes markdown`(): Unit = runBlocking {
        withServer(contentFormats = listOf(MarkupKind.PLAINTEXT, MarkupKind.MARKDOWN)) { handle ->
            val source = "class Sample { int count = 1 }"
            val uri = tempDir.resolve("PreferredPlain.groovy").toUri().toString()
            val hover = assertNotNull(openAndHover(handle, uri, source, Position(0, 20)))

            val markup = assertNotNull(hover.contents.right)
            assertEquals(MarkupKind.PLAINTEXT, markup.kind, "Expected preferred plaintext hover: ${markup.value}")
            assertFalse(markup.value.contains("```"), markup.value)
        }
    }

    @Test
    fun `hover respects markdown contentFormat capability on Groovy source`(): Unit = runBlocking {
        withServer(contentFormats = listOf(MarkupKind.MARKDOWN, MarkupKind.PLAINTEXT)) { handle ->
            val source = """
                class Greeter {
                    /** Greets the user by name. */
                    String greet(String name) {
                        return "Hello " + name
                    }
                }
            """.trimIndent()
            val uri = tempDir.resolve("GreeterMarkdown.groovy").toUri().toString()
            val hover = assertNotNull(openAndHover(handle, uri, source, Position(2, 12)))

            val markup = assertNotNull(hover.contents.right)
            assertEquals(MarkupKind.MARKDOWN, markup.kind, "Expected markdown hover: ${markup.value}")
            assertTrue(
                markup.value.contains("```groovy"),
                "Markdown hover should contain groovy fence: ${markup.value}",
            )
            assertTrue(markup.value.contains("greet"), "Expected method name in hover: ${markup.value}")
        }
    }

    @Test
    fun `hover defaults to markdown when client does not declare hover contentFormat`(): Unit = runBlocking {
        withServer(contentFormats = null) { handle ->
            val source = "class Sample { int count = 1 }"
            val uri = tempDir.resolve("Sample.groovy").toUri().toString()
            val hover = assertNotNull(openAndHover(handle, uri, source, Position(0, 20)))

            val markup = assertNotNull(hover.contents.right)
            assertEquals(MarkupKind.MARKDOWN, markup.kind)
            assertTrue(markup.value.contains("```groovy"), markup.value)
        }
    }

    private suspend fun withServer(contentFormats: List<String>?, block: suspend (TestLanguageServerHandle) -> Unit) {
        val handle = TestLanguageServerRunner().startInMemoryServer()
        try {
            handle.server.initialize(buildInitializeParams(contentFormats)).get()
            handle.server.initialized(InitializedParams())
            handle.client.awaitQuiescentStatus()
            block(handle)
        } finally {
            handle.stop()
        }
    }

    private fun buildInitializeParams(contentFormats: List<String>?): InitializeParams {
        val params = InitializeParams()
        params.workspaceFolders = listOf(WorkspaceFolder(tempDir.toUri().toString(), "hover-format-test"))
        if (contentFormats != null) {
            val hoverCaps = HoverCapabilities()
            hoverCaps.contentFormat = contentFormats
            val textDocCaps = TextDocumentClientCapabilities()
            textDocCaps.hover = hoverCaps
            val clientCaps = ClientCapabilities()
            clientCaps.textDocument = textDocCaps
            params.capabilities = clientCaps
        }
        return params
    }

    private fun openAndHover(
        handle: TestLanguageServerHandle,
        uri: String,
        content: String,
        position: Position,
    ): Hover? {
        handle.server.textDocumentService.didOpen(
            DidOpenTextDocumentParams().apply {
                textDocument = TextDocumentItem().apply {
                    this.uri = uri
                    languageId = "groovy"
                    version = 1
                    text = content
                }
            },
        )
        return handle.server.textDocumentService.hover(
            HoverParams(TextDocumentIdentifier(uri), position),
        ).get()
    }
}
