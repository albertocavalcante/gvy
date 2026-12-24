package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.nativeapi.ParserRange
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either

/** Removes a proven import while retaining comments outside its exact source span. */
internal object UnusedImportAction {
    fun create(
        uri: String,
        diagnostic: Diagnostic,
        declaration: ParserRange,
        content: String,
        version: Int?,
    ): CodeAction? {
        val start = declaration.start
        val end = declaration.end
        if (start.line != end.line || diagnostic.range.start.line != start.line) return null
        val lines = content.lines()
        val line = lines.getOrNull(start.line) ?: return null
        if (start.character < 0 || end.character > line.length || end.character <= start.character) return null
        // A compound import line needs a separate syntax-aware action.
        if (';' in line) return null
        val surroundingWhitespace = line.take(start.character).isBlank() && line.drop(end.character).isBlank()
        val range = when {
            !surroundingWhitespace -> Range(Position(start.line, start.character), Position(end.line, end.character))
            start.line < lines.lastIndex -> Range(Position(start.line, 0), Position(start.line + 1, 0))
            start.line > 0 -> Range(Position(start.line - 1, lines[start.line - 1].length), Position(start.line, line.length))
            else -> Range(Position(0, 0), Position(0, line.length))
        }
        val documentEdit = TextDocumentEdit(VersionedTextDocumentIdentifier(uri, version), listOf(TextEdit(range, "")))
        return CodeAction("Remove unused import").apply {
            kind = CodeActionKind.QuickFix
            diagnostics = listOf(diagnostic)
            edit = WorkspaceEdit(listOf(Either.forLeft<TextDocumentEdit, ResourceOperation>(documentEdit)))
        }
    }
}
