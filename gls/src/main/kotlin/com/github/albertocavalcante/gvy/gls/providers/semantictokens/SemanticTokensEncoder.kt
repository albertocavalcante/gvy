// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.semantictokens

/**
 * Encodes semantic tokens for LSP protocol transmission.
 *
 * Extracted from GroovyTextDocumentService (#950) to improve testability
 * and reduce class size.
 *
 * LSP semantic tokens are encoded as a flat integer array where each token is
 * represented by 5 consecutive integers: [deltaLine, deltaStart, length, tokenType, modifiers]
 *
 * @see [LSP Semantic Tokens Spec](
 *     https://microsoft.github.io/language-server-protocol/specifications/lsp/3.17/specification/#textDocument_semanticTokens
 * )
 */
object SemanticTokensEncoder {

    /**
     * Combine Groovy and Jenkins semantic tokens into a single unified list.
     *
     * Both token types use the same data structure, so we convert them to a common format
     * and prefer Jenkins classifications wherever their ranges overlap Groovy tokens. An overlapping
     * Groovy token is omitted in full to avoid emitting a fragment of an identifier.
     *
     * @param groovyTokens Tokens from [GroovySemanticTokenProvider]
     * @param jenkinsTokens Tokens from [JenkinsSemanticTokenProvider]
     * @return Combined list in [JenkinsSemanticTokenProvider.SemanticToken] format
     */
    fun combine(
        groovyTokens: List<GroovySemanticTokenProvider.SemanticToken>,
        jenkinsTokens: List<JenkinsSemanticTokenProvider.SemanticToken>,
    ): List<JenkinsSemanticTokenProvider.SemanticToken> {
        if (jenkinsTokens.isEmpty()) {
            return groovyTokens
        }
        val jenkinsByLine = jenkinsTokens.groupBy { it.line }
        val filteredGroovyTokens = groovyTokens.filterNot { groovy ->
            jenkinsByLine[groovy.line]?.any { jenkins ->
                groovy.startChar < jenkins.startChar + jenkins.length &&
                    jenkins.startChar < groovy.startChar + groovy.length
            } == true
        }

        return filteredGroovyTokens + jenkinsTokens
    }

    /**
     * Encode semantic tokens using LSP relative encoding format.
     *
     * Encoding rules:
     * - deltaLine: Line offset from previous token (0 if same line)
     * - deltaStart: If deltaLine == 0, offset from previous token's start
     *               If deltaLine > 0, absolute column position (reset)
     * - length: Token length in characters
     * - tokenType: Index into SemanticTokensLegend.tokenTypes
     * - modifiers: Bitfield of indices into SemanticTokensLegend.tokenModifiers
     *
     * NOTE: Tokens are sorted by line, then by startChar within each line.
     *
     * Example:
     * ```
     * Input:  [Token(line=0, char=0, len=8), Token(line=0, char=10, len=5)]
     * Output: [0, 0, 8, type, 0,  0, 10, 5, type, 0]
     *          ^--token 1-----^   ^--token 2-----^
     * ```
     *
     * @param tokens List of semantic tokens to encode
     * @return Flat list of integers in LSP encoding format (5 integers per token)
     */
    fun encode(tokens: List<JenkinsSemanticTokenProvider.SemanticToken>): List<Int> {
        if (tokens.isEmpty()) {
            return emptyList()
        }

        val encoded = ArrayList<Int>(tokens.size * INTS_PER_TOKEN)
        var prevLine = 0
        var prevChar = 0
        var prevEndChar = 0
        var hasPrevious = false

        // Sort tokens by line, then by character (skip copying when already sorted).
        val sortedTokens = if (isSorted(tokens)) {
            tokens
        } else {
            tokens.sortedWith(compareBy({ it.line }, { it.startChar }))
        }

        sortedTokens.forEach { token ->
            // LSP 3.17 forbids overlapping or zero-length tokens on the same line.
            if (token.length <= 0) return@forEach
            if (hasPrevious && token.line == prevLine && token.startChar < prevEndChar) return@forEach

            // Calculate delta line
            val deltaLine = token.line - prevLine

            // Calculate delta char (depends on whether we changed lines)
            val deltaChar = if (deltaLine == 0) {
                // Same line: relative to previous token
                token.startChar - prevChar
            } else {
                // New line: absolute position (reset)
                token.startChar
            }

            // Add encoded token (5 integers)
            encoded.add(deltaLine)
            encoded.add(deltaChar)
            encoded.add(token.length)
            encoded.add(token.tokenType)
            encoded.add(token.tokenModifiers)

            // Update tracking for next token
            prevLine = token.line
            prevChar = token.startChar
            prevEndChar = token.startChar + token.length
            hasPrevious = true
        }

        return encoded
    }

    private fun isSorted(tokens: List<JenkinsSemanticTokenProvider.SemanticToken>): Boolean {
        for (i in 1 until tokens.size) {
            val prev = tokens[i - 1]
            val curr = tokens[i]
            if (curr.line < prev.line || (curr.line == prev.line && curr.startChar < prev.startChar)) {
                return false
            }
        }
        return true
    }

    private const val INTS_PER_TOKEN = 5
}
