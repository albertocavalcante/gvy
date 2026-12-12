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
        var candidate = firstNameOccurrence(index, scope, node.name)
        val limit = index.offsetOf(scope.end)
        while (candidate != null) {
            val next = skipSourceTrivia(index.text, afterName(candidate, limit), limit)
            if (next < limit && index.text[next] == '(') break
            candidate = firstNameOccurrence(index, Range(candidate.end, scope.end), node.name)
        }
        return candidate
    }

    // The edit covers only the spelling, even for a triple-quoted Groovy method name.
    private fun afterName(candidate: Range, limit: Int): Int {
        val start = index.offsetOf(candidate.start)
        val end = index.offsetOf(candidate.end)
        val quote = index.text.getOrNull(end) ?: return end
        if (quote != '\'' && quote != '"') return end
        val triple = "$quote$quote$quote"
        val delimiter = if (index.text.startsWith(triple, end)) triple else quote.toString()
        val closingEnd = end + delimiter.length
        val paired = index.text.startsWith(delimiter, start - delimiter.length)
        return if (paired && closingEnd <= limit) closingEnd else end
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
