// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.groovyparser.ast.isScriptSafe
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.gvy.spock.SpecificationStatus
import com.github.albertocavalcante.gvy.spock.SpockSourceContext
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.ast.stmt.Statement
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either

internal data class SpockTableRequest(
    val uri: String,
    val content: String,
    val module: ModuleNode?,
    val selection: Range,
    val only: List<String>? = null,
    val version: DocumentVersion? = null,
    /** True when the compile that produced [module] reported errors, so classes may be missing. */
    val isPartial: Boolean = false,
    /** Remembered verdicts for this document (#1387); null disables recording and recall. */
    val verdicts: SpockVerdictMemory.Access? = null,
)

/**
 * Aligns unambiguous, single-line Spock tables without evaluating their cells.
 *
 * The edit changes source, so it is offered only for a confident [SpecificationStatus.SPECIFICATION]
 * (#1211: a heuristic alone cannot justify a source-changing edit). UNCERTAIN classes, for example a
 * star-imported `Specification` without Spock on the compile classpath, get no action until target
 * evidence can decide them (#1285 step 2, #1211 row 5).
 *
 * Known gap: a degraded compile loses the action for specs proven only by resolution (a star-imported
 * `Specification`, a base from a jar or another workspace file). The parser retries at CONVERSION, where
 * nothing resolves, when a class degrades into a Script or the compiler fails without a collected error
 * (for example a classpath missing the Groovy runtime). Ordinary collected errors keep the resolved AST,
 * and syntax errors leave no compiled snapshot at all. Specs spelled `extends spock.lang.Specification`
 * or with an explicit import stay confident.
 *
 * A spec whose base file currently fails to compile keeps the action through [SpockVerdictMemory]: an
 * UNCERTAIN class is treated as a spec only when the last clean compile proved it and the degraded part is
 * that same base (#1387). The memory is read here only; completion and definition never consume it.
 */
internal object SpockTableAction {
    private const val MAX_COLUMNS = 256
    private val tableOperators = setOf("|", "||")
    private val separator = Regex("\\s*(\\|\\|?)\\s*")

    fun createActions(request: SpockTableRequest): List<CodeAction> {
        if (request.only?.any(::matchesKind) == false) return emptyList()
        val module = request.module ?: return emptyList()
        val textIndex = TextIndex(request.content)
        val tokenIndex = lazy { GroovyTokenIndex.build(request.content) }
        val source = SpockSourceContext.from(module, request.isPartial)
        val recalled = request.verdicts?.exchange(module, source).orEmpty()
        return source.classes
            .filter { !it.classNode.isScriptSafe() }
            .filter {
                it.status == SpecificationStatus.SPECIFICATION ||
                    (it.status == SpecificationStatus.UNCERTAIN && it.classNode.name in recalled)
            }
            .flatMap { it.classNode.methods }
            .flatMap { method ->
                val collector = TableCollector(textIndex, tokenIndex)
                (method.code as? BlockStatement)?.statements.orEmpty().forEach(collector::accept)
                collector.finish()
            }
            .mapNotNull { table -> createAction(request.uri, table, request.selection, request.version) }
    }

    private fun matchesKind(requested: String): Boolean =
        requested.isEmpty() || requested == CodeActionKind.RefactorRewrite ||
            CodeActionKind.RefactorRewrite.startsWith("$requested.")

    private data class Row(
        val cells: List<String>,
        val separators: List<String>,
        val range: Range,
        val isHeader: Boolean,
        val original: String,
    )

    private class TableCollector(private val textIndex: TextIndex, private val tokenIndex: Lazy<GroovyTokenIndex>) {
        private val tables = mutableListOf<List<Row>>()
        private var rows = mutableListOf<Row>()
        private var inWhere = false
        private var invalidTable = false

        fun accept(statement: Statement) {
            statement.statementLabels?.lastOrNull()?.let(::startBlock)
            if (inWhere) acceptExpression((statement as? ExpressionStatement)?.expression)
        }

        private fun startBlock(label: String) {
            flush()
            inWhere = when (label) {
                "where" -> true
                "and", "combined" -> inWhere
                else -> false
            }
        }

        private fun acceptExpression(expression: Expression?) {
            val row = expression?.let { row(it, textIndex, tokenIndex) }
            if (row != null) {
                rows.add(row)
            } else if (expression is BinaryExpression && expression.operation.text in tableOperators) {
                invalidTable = true
            } else {
                flush()
            }
        }

        fun finish(): List<List<Row>> {
            flush()
            return tables
        }

        private fun flush() {
            if (rows.isNotEmpty() && !invalidTable) tables.add(rows)
            rows = mutableListOf()
            invalidTable = false
        }
    }

    private class OperatorMarker(val expression: BinaryExpression)

    private class FlattenedRow(val cells: List<Expression>, val operators: List<BinaryExpression>)

    private class RowSlice(
        val line: Int,
        val lineStartOffset: Int,
        val source: String,
        val textIndex: TextIndex,
        val tokenIndex: Lazy<GroovyTokenIndex>,
    )

    private fun flatten(expression: Expression): FlattenedRow? {
        val cells = mutableListOf<Expression>()
        val operators = mutableListOf<BinaryExpression>()
        val pending = ArrayDeque<Any>()
        pending.addLast(expression)
        while (pending.isNotEmpty()) {
            if (pending.size + cells.size > MAX_COLUMNS) return null
            val next = pending.removeLast()
            when {
                next is OperatorMarker -> operators.add(next.expression)
                next is BinaryExpression && next.operation.text in tableOperators -> {
                    pending.addLast(next.rightExpression)
                    pending.addLast(OperatorMarker(next))
                    pending.addLast(next.leftExpression)
                }
                next is Expression -> cells.add(next)
            }
        }
        return FlattenedRow(cells, operators)
    }

    @Suppress("ReturnCount") // Decline source ranges that cannot be rewritten without ambiguity.
    private fun row(expression: Expression, textIndex: TextIndex, tokenIndex: Lazy<GroovyTokenIndex>): Row? {
        val flattened = flatten(expression) ?: return null
        val cells = flattened.cells
        if (cells.size < 2 || flattened.operators.size != cells.size - 1) return null
        val line = utf16Start(cells.first().lineNumber, cells.first().columnNumber, textIndex)?.line ?: return null
        val lineRange = textIndex.lineRange(line) ?: return null
        val lineStartOffset = textIndex.offsetOf(lineRange.start)
        val source = textIndex.text.substring(lineStartOffset, textIndex.offsetOf(lineRange.end))
        val slice = RowSlice(line, lineStartOffset, source, textIndex, tokenIndex)
        val ranges = resolveCellRanges(flattened, slice) ?: return null
        val rowStart = ranges.first().first
        val rowEnd = ranges.last().last + 1
        if (source.take(rowStart).isNotBlank() || source.drop(rowEnd).isNotBlank()) return null
        val separators = extractSeparators(source, ranges) ?: return null
        // NOTE: Comments inside cells are conservatively left for the general Groovy formatter.
        if (hasCommentInRange(tokenIndex.value, lineStartOffset + rowStart, lineStartOffset + rowEnd)) return null
        val text = ranges.map { source.substring(it).trim() }
        return Row(
            text,
            separators,
            Range(Position(line, rowStart), Position(line, rowEnd)),
            cells.all { it is VariableExpression },
            source.substring(rowStart, rowEnd),
        )
    }

    private fun utf16Start(groovyLine: Int, groovyColumn: Int, textIndex: TextIndex): Position? {
        if (groovyLine < 1 || groovyColumn < 1) return null
        return textIndex.utf16Position(Position(groovyLine - 1, groovyColumn - 1))
    }

    private fun cellStartChars(flattened: FlattenedRow, slice: RowSlice): Pair<List<Int>, List<Int>>? {
        val groovyLine = flattened.cells.first().lineNumber
        if (flattened.cells.any { it.lineNumber != groovyLine || it.lastLineNumber != groovyLine }) return null
        val cellStarts = flattened.cells.map { utf16Start(it.lineNumber, it.columnNumber, slice.textIndex) }
        val opStarts = flattened.operators.map {
            utf16Start(it.operation.startLine, it.operation.startColumn, slice.textIndex)
        }
        val allOnLine = cellStarts.all { it?.line == slice.line } && opStarts.all { it?.line == slice.line }
        return if (allOnLine) {
            cellStarts.mapNotNull { it?.character } to opStarts.mapNotNull { it?.character }
        } else {
            null
        }
    }

    private fun resolveCellRanges(flattened: FlattenedRow, slice: RowSlice): List<IntRange>? {
        val (cellStarts, opStarts) = cellStartChars(flattened, slice) ?: return null
        val cells = flattened.cells
        val ranges = ArrayList<IntRange>(cells.size)
        for (index in 0 until cells.lastIndex) {
            val startChar = cellStarts[index]
            var endChar = minOf(opStarts[index], slice.source.length)
            while (endChar > startChar && slice.source[endChar - 1].isWhitespace()) endChar--
            ranges.add(startChar until endChar)
        }
        val lastStart = cellStarts.last()
        val lastEnd = lastCellEndChar(cells.last(), lastStart, slice) ?: return null
        ranges.add(lastStart until lastEnd)
        val allValid = ranges.all { it.first >= 0 && !it.isEmpty() && it.last < slice.source.length }
        return ranges.takeIf { allValid }
    }

    private fun lastCellEndChar(cell: Expression, startChar: Int, slice: RowSlice): Int? {
        if (cell.lastLineNumber < 1 || cell.lastColumnNumber < 1) return null
        val targetEndCol = cell.lastColumnNumber - 1
        val cellStartOffset = slice.lineStartOffset + startChar
        val lineEndOffset = slice.lineStartOffset + slice.source.length
        var matchedEnd: Int? = null
        slice.tokenIndex.value.visitDefaultChannelTokens { _, tokenStart, tokenEnd ->
            if (tokenStart >= lineEndOffset) return@visitDefaultChannelTokens false
            if (tokenStart < cellStartOffset || tokenEnd > lineEndOffset) return@visitDefaultChannelTokens true
            val cpStart = slice.textIndex
                .codePointPosition(Position(slice.line, tokenStart - slice.lineStartOffset))
                ?.character
            if (cpStart != null && cpStart + (tokenEnd - tokenStart) == targetEndCol) {
                matchedEnd = tokenEnd - slice.lineStartOffset
            }
            true
        }
        return matchedEnd ?: slice.textIndex
            .utf16Position(Position(cell.lastLineNumber - 1, targetEndCol))
            ?.takeIf { it.line == slice.line }
            ?.character
    }

    private fun extractSeparators(source: String, ranges: List<IntRange>): List<String>? {
        val matched = ranges.zipWithNext().map { (left, right) ->
            if (left.last < right.first) {
                separator.matchEntire(source.substring(left.last + 1, right.first))?.groupValues?.get(1)
            } else {
                null
            }
        }
        return if (matched.any { it == null }) null else matched.filterNotNull()
    }

    private fun hasCommentInRange(tokenIndex: GroovyTokenIndex, start: Int, end: Int): Boolean {
        var offset = start
        while (offset < end) {
            if (tokenIndex.isInComment(offset)) return true
            offset++
        }
        return false
    }

    @Suppress("ReturnCount") // Each guard rejects an unsafe or unnecessary edit.
    private fun createAction(uri: String, table: List<Row>, selection: Range, version: DocumentVersion?): CodeAction? {
        if (table.size < 2 || !table.first().isHeader) return null
        val header = table.first()
        if (table.any { it.cells.size != header.cells.size || it.separators != header.separators }) return null
        val range = Range(header.range.start, table.last().range.end)
        if (compare(selection.end, range.start) < 0 || compare(selection.start, range.end) > 0) return null
        val widths = header.cells.indices.map { column -> table.maxOf { it.cells[column].length } }
        val edits = table.map { row ->
            val replacement = row.cells.mapIndexed { column, cell ->
                if (column == row.cells.lastIndex) cell else cell.padEnd(widths[column])
            }.reduceIndexed { index, text, cell -> text + " ${row.separators[index - 1]} " + cell }
            TextEdit(row.range, replacement)
        }
        if (edits.map { it.newText } == table.map { it.original }) return null
        return CodeAction("Align Spock data table").apply {
            kind = CodeActionKind.RefactorRewrite
            val document = VersionedTextDocumentIdentifier(uri, version?.value)
            edit = WorkspaceEdit(listOf(Either.forLeft(TextDocumentEdit(document, edits))))
        }
    }

    private fun compare(left: Position, right: Position): Int =
        if (left.line == right.line) left.character.compareTo(right.character) else left.line.compareTo(right.line)
}
