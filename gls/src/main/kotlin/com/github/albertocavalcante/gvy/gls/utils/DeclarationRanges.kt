// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.utils

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.MethodNode
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/** Locate identifiers in a captured source, excluding annotations, parameters and bodies from method headers. */
internal class DeclarationRanges(private val index: TextIndex, private val owned: (ASTNode) -> Boolean = { true }) {
    fun range(node: ASTNode): Range? {
        if (!owned(node)) return null
        return index.utf16Range(
            Range(
                Position(node.lineNumber - 1, node.columnNumber - 1),
                Position(node.lastLineNumber - 1, node.lastColumnNumber - 1),
            ),
        )?.takeIf { index.offsetOf(it.start) <= index.offsetOf(it.end) }
    }

    fun methodName(node: MethodNode): Range? {
        val after: List<ASTNode> = node.annotations.orEmpty() + node.genericsTypes?.toList().orEmpty()
        val scope = scope(node, after, listOfNotNull(node.parameters.firstOrNull(), node.code)) ?: return null
        return findMethodName(node.name, index.offsetOf(scope.start), index.offsetOf(scope.end))
    }

    // A raw search can select a comment such as /* read() */ before a quoted method.
    private fun findMethodName(name: String, start: Int, limit: Int): Range? {
        val text = index.text
        var at = skipSourceTrivia(text, start, limit)
        while (at < limit) {
            val end = sourceIdentifierEnd(text, at, limit) ?: skipLiteralOrComment(text, at).coerceAtLeast(at + 1)
            val next = skipSourceTrivia(text, end, limit)
            if (next < limit && text[next] == '(') {
                val offset = spellingOffset(text.substring(at, end), name)
                if (offset != null) {
                    val from = at + offset
                    return Range(index.positionOf(from), index.positionOf(from + name.length))
                }
            }
            at = next
        }
        return null
    }

    private fun spellingOffset(token: String, name: String): Int? {
        if (token == name) return 0
        val quote = token.first()
        if (quote != '\'' && quote != '"') return null
        val triple = "$quote$quote$quote"
        val delimiter = if (token.startsWith(triple)) triple else quote.toString()
        return delimiter.length.takeIf { token == "$delimiter$name$delimiter" }
    }

    fun scope(node: ASTNode, after: List<ASTNode>, before: List<ASTNode>): Range? {
        val original = range(node) ?: return null
        var start = index.offsetOf(original.start)
        var end = index.offsetOf(original.end)
        after.mapNotNull { range(it) }.forEach {
            val offset = index.offsetOf(it.end)
            if (offset in (start + 1)..end) start = offset
        }
        before.mapNotNull { range(it) }.forEach {
            val offset = index.offsetOf(it.start)
            if (offset in (start + 1) until end) end = offset
        }
        return if (start < end) Range(index.positionOf(start), index.positionOf(end)) else null
    }
}
