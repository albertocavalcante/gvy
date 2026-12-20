// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.model

/**
 * Compiler-free syntax facts required to compute code folding ranges for a single Groovy document (#2880, #2882).
 *
 * [structuralRanges], [importRanges], and [CommentFact.start] use 1-based, LF-only Unicode code-point [Position]
 * coordinates (matching Groovy/Parrot parser coordinates). Consumers project them onto protocol UTF-16 positions so
 * folding handles LF, CRLF, bare CR, and supplementary Unicode characters without depending on any compiler AST or
 * lexer.
 */
data class DocumentFoldingFacts(
    val structuralRanges: List<Range> = emptyList(),
    val importRanges: List<Range> = emptyList(),
    val comments: List<CommentFact> = emptyList(),
) {
    companion object {
        val EMPTY = DocumentFoldingFacts()
    }
}

/**
 * A comment token extracted from source for comment folding and import-group trivia skipping.
 */
data class CommentFact(val start: Position, val text: String, val isBlock: Boolean)
