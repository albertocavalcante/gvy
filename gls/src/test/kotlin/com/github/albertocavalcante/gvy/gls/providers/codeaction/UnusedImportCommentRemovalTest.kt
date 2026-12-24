package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.Formatter
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UnusedImportCommentRemovalTest {
    @Test
    fun `removing an unused import preserves a following multiline comment opener`() = runBlocking {
        checkRemoval("import java.util.List /* explanation\ncomment */\nclass Example {}\n", 0, " /* explanation\ncomment */\nclass Example {}\n")
    }

    @Test
    fun `removing an unused import preserves a preceding multiline comment closer`() = runBlocking {
        checkRemoval("/* explanation\n */ import java.util.List\nclass Example {}\n", 1, "/* explanation\n */ \nclass Example {}\n")
    }

    @Test
    fun `native unused import diagnostics offer the same safe edit and preserve a trailing comment`() = runBlocking {
        checkRemoval("import java.util.List // explanation\nclass Example {}\n", 0, " // explanation\nclass Example {}\n", "unused-import", "Groovy")
    }

    private suspend fun checkRemoval(
        source: String,
        line: Int,
        expected: String,
        code: String = "UnusedImport",
        diagnosticSource: String = "CodeNarc",
    ) {
        val uri = URI.create("file:///comments/Example.groovy")
        val documents = DocumentProvider()
        val compilation = GroovyCompilationService(
            parentClassLoader = groovy.transform.CompileStatic::class.java.classLoader,
            documentProvider = documents,
        )
        try {
            documents.put(uri, source, 3)
            assertTrue(compilation.compile(uri, source).isSuccess)
            val range = Range(Position(line, 0), Position(line, 1))
            val diagnostic = Diagnostic(range, "Unused import").apply {
                this.code = Either.forLeft(code)
                this.source = diagnosticSource
            }
            val actions = CodeActionProvider(compilation, documents, Formatter { it }).provideCodeActions(
                CodeActionParams(TextDocumentIdentifier(uri.toString()), range, CodeActionContext(listOf(diagnostic))),
            )
            val action = assertNotNull(actions.singleOrNull { it.title == "Remove unused import" })
            val workspaceEdit = assertNotNull(action.edit)
            val edits = workspaceEdit.documentChanges?.singleOrNull()?.left?.edits
                ?: workspaceEdit.changes?.get(uri.toString())
            val edit = assertNotNull(edits?.singleOrNull())
            val changed = applyEdit(source, edit)
            assertEquals(expected, changed)
            assertTrue(compilation.compileTransient(URI.create("file:///comments/After.groovy"), changed).isSuccessful)
        } finally {
            compilation.shutdown()
        }
    }

    private fun applyEdit(source: String, edit: TextEdit): String {
        fun offset(position: Position) = source.lineSequence().take(position.line).sumOf { it.length + 1 } + position.character
        return source.replaceRange(offset(edit.range.start), offset(edit.range.end), edit.newText)
    }
}
