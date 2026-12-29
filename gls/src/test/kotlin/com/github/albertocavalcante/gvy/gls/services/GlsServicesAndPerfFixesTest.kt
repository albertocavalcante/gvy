// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceScanner
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.FormattingOptions
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

class GlsServicesAndPerfFixesTest {

    @Test
    fun `GroovyFormattingService discards stale edit when document changes during format`(): Unit = runBlocking {
        val uri = URI.create("file:///Sample.groovy")
        val provider = DocumentProvider().apply { put(uri, "def x=1") }
        val service = GroovyFormattingService(
            formatter = Formatter { text ->
                // Simulate a concurrent user edit arriving while formatting runs.
                provider.put(uri, "def x = 2")
                text.replace("=", " = ")
            },
            documentProvider = provider,
            client = { null },
        )

        val edits = service.format(
            DocumentFormattingParams(TextDocumentIdentifier(uri.toString()), FormattingOptions(4, true)),
        )
        assertTrue(edits.isEmpty(), "Stale formatting edits must be discarded after concurrent edit")
    }

    @Test
    fun `WorkspaceScanner handles regex metacharacters in glob pattern and early termination`(@TempDir tempDir: Path) {
        val file1 = tempDir.resolve("Test[1].groovy")
        val file2 = tempDir.resolve("Other.groovy")
        Files.writeString(file1, "class A {}")
        Files.writeString(file2, "class B {}")

        val scanner = WorkspaceScanner()
        val matched = scanner.findGroovyFiles(listOf(tempDir), "Test[1].*").toList()
        assertEquals(listOf(file1), matched)

        // Early termination must not leak directory handles.
        assertEquals(1, scanner.findGroovyFiles(listOf(tempDir)).take(1).toList().size)
    }
}
