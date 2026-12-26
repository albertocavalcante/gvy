// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls

import com.github.albertocavalcante.gvy.gls.gradle.WORKSPACE_NOT_TRUSTED
import com.github.albertocavalcante.gvy.gls.services.GroovyLanguageClient
import com.github.albertocavalcante.gvy.gls.services.StatusNotification
import io.mockk.every
import io.mockk.mockk
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.WorkspaceFolder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupNotificationTest {
    @Test
    fun `delayed startup reports progress then disabled import without a premature success`(@TempDir root: Path) {
        Files.writeString(root.resolve("build.gradle"), "throw new Exception('disabled build ran')")
        val messages = CopyOnWriteArrayList<String>()
        val statuses = CopyOnWriteArrayList<StatusNotification>()
        val resolving = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val settled = CompletableFuture<StatusNotification>()
        val client = mockk<GroovyLanguageClient>(relaxed = true)
        every { client.showMessage(any()) } answers {
            messages.add(firstArg<MessageParams>().message)
        }
        every { client.groovyStatus(any()) } answers {
            val status = firstArg<StatusNotification>()
            statuses.add(status)
            if (status.quiescent) {
                settled.complete(status)
            } else if (status.message == "Resolving build dependencies...") {
                resolving.countDown()
                check(resume.await(30, TimeUnit.SECONDS))
            }
        }
        val server = GroovyLanguageServer(trustFromClient = true, exitProcess = {})
        try {
            server.connect(client)
            server.initialize(
                InitializeParams().apply {
                    workspaceFolders = listOf(WorkspaceFolder(root.toUri().toString(), "workspace"))
                    capabilities = ClientCapabilities()
                },
            ).get(30, TimeUnit.SECONDS)
            val startup = CompletableFuture.runAsync { server.initialized(InitializedParams()) }
            assertTrue(resolving.await(30, TimeUnit.SECONDS))
            assertEquals("Initializing workspace...", statuses.first().message)
            assertFalse(statuses.any { it.quiescent })
            assertFalse(messages.any { it.contains("ready", ignoreCase = true) })
            resume.countDown()
            startup.get(30, TimeUnit.SECONDS)

            assertEquals(WORKSPACE_NOT_TRUSTED, settled.get(60, TimeUnit.SECONDS).errorCode)
            assertTrue("Resolving build dependencies..." in messages)
            assertFalse(messages.any { it == "Groovy Language Server is ready!" })
        } finally {
            resume.countDown()
            server.shutdown().get(30, TimeUnit.SECONDS)
        }
    }
}
