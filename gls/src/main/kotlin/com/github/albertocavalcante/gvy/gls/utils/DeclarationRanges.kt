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
            var next = skipSourceTrivia(index.text, index.offsetOf(candidate.end), limit)
            val before = index.offsetOf(candidate.start) - 1
            if (next < limit) {
                val closingQuote = index.text[next] in "\"'"
                val matchingOpen = before >= 0 && index.text[before] == index.text[next]
                if (closingQuote && matchingOpen) next = skipSourceTrivia(index.text, next + 1, limit)
            }
            if (next < limit && index.text[next] == '(') break
            candidate = firstNameOccurrence(index, Range(candidate.end, scope.end), node.name)
        }
        return candidate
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
