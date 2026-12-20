// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.folding

import com.github.albertocavalcante.groovyparser.api.model.CommentFact
import com.github.albertocavalcante.groovyparser.api.model.DocumentFoldingFacts
import com.github.albertocavalcante.groovyparser.api.model.Position
import com.github.albertocavalcante.groovyparser.api.model.Range
import com.github.albertocavalcante.groovyparser.ast.Comment
import com.github.albertocavalcante.groovyparser.ast.CompilationUnit
import com.github.albertocavalcante.groovyparser.ast.ImportDeclaration
import com.github.albertocavalcante.groovyparser.ast.Node
import com.github.albertocavalcante.groovyparser.ast.body.ClassDeclaration
import com.github.albertocavalcante.groovyparser.ast.body.ConstructorDeclaration
import com.github.albertocavalcante.groovyparser.ast.body.MethodDeclaration
import com.github.albertocavalcante.groovyparser.ast.body.TypeDeclaration
import com.github.albertocavalcante.groovyparser.ast.expr.ClosureExpr
import com.github.albertocavalcante.groovyparser.ast.stmt.BlockStatement
import com.github.albertocavalcante.groovyparser.Range as CoreRange

/**
 * Compiler-free extractor that projects `:parser:core`'s own [CompilationUnit] AST into [DocumentFoldingFacts]
 * (#2880, #2882).
 *
 * Demonstrates that the same `:parser:api` folding port is served without any `org.codehaus.groovy` dependency once a
 * syntax frontend produces a `:parser:core` tree.
 */
object CoreFoldingFactsExtractor {

    /**
     * Walks [unit] and extracts structural ranges, import ranges, and comments into [DocumentFoldingFacts].
     */
    fun extract(unit: CompilationUnit, source: String, checkCancelled: () -> Unit = {}): DocumentFoldingFacts {
        val structuralRanges = mutableListOf<Range>()
        val importRanges = mutableListOf<Range>()

        collectNodes(unit, structuralRanges, importRanges, checkCancelled)

        val lineOffsets = computeLineOffsets(source)
        val comments = extractComments(unit, source, lineOffsets, checkCancelled)

        return DocumentFoldingFacts(
            structuralRanges = structuralRanges,
            importRanges = importRanges,
            comments = comments,
        )
    }

    private fun collectNodes(
        node: Node,
        structuralRanges: MutableList<Range>,
        importRanges: MutableList<Range>,
        checkCancelled: () -> Unit,
    ) {
        checkCancelled()
        val syntaxRange = node.range?.toSyntaxRange()
        if (syntaxRange != null) {
            when {
                node is ImportDeclaration -> importRanges.add(syntaxRange)
                isFoldableStructure(node) -> structuralRanges.add(syntaxRange)
            }
        }
        for (child in node.getChildNodes()) {
            collectNodes(child, structuralRanges, importRanges, checkCancelled)
        }
    }

    private fun isFoldableStructure(node: Node): Boolean = when (node) {
        is MethodDeclaration,
        is ConstructorDeclaration,
        is BlockStatement,
        is ClosureExpr,
        -> true
        is TypeDeclaration -> node !is ClassDeclaration || !node.isScript
        else -> false
    }

    private fun extractComments(
        unit: CompilationUnit,
        source: String,
        lineOffsets: IntArray,
        checkCancelled: () -> Unit,
    ): List<CommentFact> {
        val seen = linkedSetOf<CoreRange>()
        val comments = mutableListOf<CommentFact>()
        for (comment in unit.getAllContainedComments()) {
            checkCancelled()
            val range = comment.range
            if (range != null && seen.add(range)) {
                toCommentFact(comment, range, source, lineOffsets)?.let(comments::add)
            }
        }
        return comments
    }

    private fun toCommentFact(
        comment: Comment,
        range: CoreRange,
        source: String,
        lineOffsets: IntArray,
    ): CommentFact? {
        val startOffset = offsetOf(range.begin.line, range.begin.column, lineOffsets, source.length) ?: return null
        val endOffset = offsetOf(range.end.line, range.end.column, lineOffsets, source.length) ?: return null
        if (endOffset <= startOffset) return null

        val rawText = source.substring(startOffset, endOffset)
        val isBlock = if (comment.isBlockComment) {
            if (!rawText.startsWith("/*") || !rawText.endsWith("*/")) return null
            true
        } else {
            if (!rawText.startsWith("//") && !rawText.startsWith("#!")) return null
            false
        }
        return CommentFact(
            start = lfCodePointPosition(source, startOffset),
            text = rawText,
            isBlock = isBlock,
        )
    }

    /**
     * Converts a UTF-16 [offset] in [source] into 1-based LF-only Unicode code-point coordinates, matching the
     * [DocumentFoldingFacts] coordinate contract even when [source] contains bare CR line endings or supplementary
     * characters earlier on the line.
     */
    private fun lfCodePointPosition(source: String, offset: Int): Position {
        var line = 1
        var lineStart = 0
        for (i in 0 until offset) {
            if (source[i] == '\n') {
                line++
                lineStart = i + 1
            }
        }
        val column = source.codePointCount(lineStart, offset) + 1
        return Position(line = line, column = column)
    }

    private fun CoreRange.toSyntaxRange(): Range? {
        val hasValidStart = begin.line >= 1 && begin.column >= 1
        val hasValidEnd = end.line >= 1 && end.column >= 1
        if (!hasValidStart || !hasValidEnd) return null
        return Range(
            start = Position(line = begin.line, column = begin.column),
            end = Position(line = end.line, column = end.column),
        )
    }

    private fun computeLineOffsets(source: String): IntArray {
        val offsets = mutableListOf(0)
        var i = 0
        while (i < source.length) {
            if (source[i] == '\n') {
                offsets.add(i + 1)
            } else if (source[i] == '\r') {
                if (i + 1 < source.length && source[i + 1] == '\n') {
                    i++
                }
                offsets.add(i + 1)
            }
            i++
        }
        return offsets.toIntArray()
    }

    private fun offsetOf(line: Int, column: Int, lineOffsets: IntArray, sourceLength: Int): Int? {
        if (line < 1 || line > lineOffsets.size || column < 1) return null
        val offset = lineOffsets[line - 1] + column - 1
        return offset.takeIf { it in 0..sourceLength }
    }
}
