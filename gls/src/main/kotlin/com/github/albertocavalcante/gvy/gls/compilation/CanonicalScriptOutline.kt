// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind

/** Detached data, bounded before recursion; each query receives fresh mutable LSP objects. */
internal class CanonicalScriptOutline private constructor(private val roots: List<Node>) {
    fun materialize(): List<DocumentSymbol> = roots.map(Node::materialize)

    private data class Point(val line: Int, val character: Int) {
        fun materialize() = Position(line, character)
        companion object {
            fun from(position: Position) = Point(position.line, position.character)
        }
    }

    private data class Span(val start: Point, val end: Point) {
        fun materialize() = Range(start.materialize(), end.materialize())
        companion object {
            fun from(range: Range) = Span(Point.from(range.start), Point.from(range.end))
        }
    }

    private data class Node(
        val name: String,
        val kind: SymbolKind,
        val detail: String?,
        val range: Span,
        val selection: Span,
        val children: List<Node>?,
    ) {
        fun materialize(): DocumentSymbol =
            DocumentSymbol(name, kind, range.materialize(), selection.materialize()).also {
                it.detail = detail
                it.children = children?.map(Node::materialize)
            }
    }

    private class Freezer {
        private var remaining = MAX_SYMBOLS

        fun freeze(symbol: DocumentSymbol, depth: Int): Node? {
            if (depth > MAX_DEPTH || remaining-- <= 0) return null
            val children = symbol.children?.map { freeze(it, depth + 1) ?: return null }
            return Node(
                symbol.name,
                symbol.kind,
                symbol.detail,
                Span.from(symbol.range),
                Span.from(symbol.selectionRange),
                children,
            )
        }
    }

    companion object {
        const val MAX_SYMBOLS = 4096
        private const val MAX_DEPTH = 32

        fun from(outline: List<DocumentSymbol>): CanonicalScriptOutline? {
            val freezer = Freezer()
            return CanonicalScriptOutline(outline.map { freezer.freeze(it, 0) ?: return null })
        }
    }
}

/** The cache must still contain this exact entry and the producer's evidence must still agree. */
internal class VerifiedScriptOutline(
    val outline: CanonicalScriptOutline,
    val partial: Boolean,
    val isCurrent: (() -> Unit) -> Boolean,
)
