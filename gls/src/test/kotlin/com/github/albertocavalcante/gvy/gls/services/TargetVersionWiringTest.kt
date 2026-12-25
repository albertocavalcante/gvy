// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.GroovyLanguageServer
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The server wiring: a compile reports its target through the notice and `groovy/runtimeFacts`. */
class TargetVersionWiringTest {
    @TempDir
    lateinit var workspace: Path

    private fun server(client: LanguageClient): GroovyLanguageServer {
        val server = GroovyLanguageServer()
        server.connect(client)
        server.initialize(InitializeParams().apply { capabilities = ClientCapabilities() }).get()
        return server
    }

    @Test
    fun `a compiled file under an override that differs from the loaded compiler is announced and reported`(): Unit =
        runBlocking {
            val client = mockk<LanguageClient>(relaxed = true)
            val server = server(client)
            try {
                server.workspaceService.didChangeConfiguration(
                    DidChangeConfigurationParams(mapOf("groovy.language.version" to "6.0.2")),
                )
                val endpoint = server.textDocumentService as GroovyTextDocumentService
                endpoint.diagnose(workspace.resolve("A.groovy").toUri(), "class A {}\n")

                val messages = mutableListOf<MessageParams>().also { verify { client.showMessage(capture(it)) } }
                val notice = messages.single { it.message.contains("6.0.2") }.message
                assertTrue(notice.contains("from the groovy.language.version setting"), notice)
                val target = server.runtimeFacts().join().asJsonObject.getAsJsonObject("targetVersions")
                    .getAsJsonObject("workspace")
                assertEquals("6.0.2", target.get("version").asString)
                assertEquals("override", target.get("source").asString)
                assertTrue(target.get("mismatch").asBoolean)
            } finally {
                server.shutdown().get()
            }
        }
}
