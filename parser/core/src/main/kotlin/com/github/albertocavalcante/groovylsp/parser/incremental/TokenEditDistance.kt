// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovylsp.parser.incremental

/**
 * Maps positions between original and revised document versions using token-based alignment.
 *
 * This is inspired by Metals' TokenEditDistance pattern (`scalameta/metals`,
 * `metals/src/main/scala/scala/meta/internal/parsing/TokenEditDistance.scala`), which allows
 * navigation features to work on stale buffers by aligning tokens between document versions.
 *
 * @see <a href="https://github.com/scalameta/metals">Scalameta Metals</a>
 */
class TokenEditDistance private constructor(
    private val originalLines: List<String>,
    private val revisedLines: List<String>,
    private val lineMapping: Map<Int, Int>,
    private val reverseLineMapping: Map<Int, Int>,
    private val sortedOriginalKeys: IntArray,
    private val sortedRevisedKeys: IntArray,
) {
    /**
     * Maps a position from the original document to the revised document.
     *
     * @param position Position in the original document
     * @return Corresponding position in the revised document, or the closest match
     */
    fun toRevised(position: Position): Position {
        if (originalLines.isEmpty() || revisedLines.isEmpty()) {
            return Position(0, 0)
        }

        val mappedLine = lineMapping[position.line]
        if (mappedLine != null) {
            // Direct line mapping exists
            val originalLine = originalLines.getOrNull(position.line) ?: ""
            val revisedLine = revisedLines.getOrNull(mappedLine) ?: ""
            val mappedColumn = mapColumn(originalLine, revisedLine, position.column)
            return Position(mappedLine, mappedColumn)
        }

        // No direct mapping - find closest line
        val closestLine = findClosestMappedLine(position.line, sortedOriginalKeys, lineMapping, revisedLines)
        val maxColumn = revisedLines.getOrNull(closestLine)?.length ?: 0
        return Position(closestLine, position.column.coerceAtMost(maxColumn))
    }

    /**
     * Maps a position from the revised document back to the original document.
     *
     * @param position Position in the revised document
     * @return Corresponding position in the original document, or the closest match
     */
    fun toOriginal(position: Position): Position {
        if (originalLines.isEmpty() || revisedLines.isEmpty()) {
            return Position(0, 0)
        }

        val mappedLine = reverseLineMapping[position.line]
        if (mappedLine != null) {
            val originalLine = originalLines.getOrNull(mappedLine) ?: ""
            val revisedLine = revisedLines.getOrNull(position.line) ?: ""
            val mappedColumn = mapColumn(revisedLine, originalLine, position.column)
            return Position(mappedLine, mappedColumn)
        }

        val closestLine = findClosestMappedLine(position.line, sortedRevisedKeys, reverseLineMapping, originalLines)
        val maxColumn = originalLines.getOrNull(closestLine)?.length ?: 0
        return Position(closestLine, position.column.coerceAtMost(maxColumn))
    }

    private fun mapColumn(fromLine: String, toLine: String, column: Int): Int {
        if (fromLine == toLine) return column
        if (column >= fromLine.length) return toLine.length.coerceAtLeast(0)

        // Find token at column in fromLine and locate it in toLine
        val tokenInfo = findTokenAt(fromLine, column)
        if (tokenInfo != null) {
            val (token, tokenStart) = tokenInfo
            val indexInToLine = toLine.indexOf(token)
            if (indexInToLine >= 0) {
                val offsetInToken = column - tokenStart
                return indexInToLine + offsetInToken
            }
        }

        // Fallback: proportional mapping
        return (column.toDouble() / fromLine.length * toLine.length).toInt()
    }

    // TODO: Enhance tokenization to handle operators and punctuation.
    //   Current implementation only recognizes alphanumeric tokens. For better column mapping,
    //   consider identifying operators (., [, ], +, etc.) and punctuation as separate tokens.
    //   This would improve accuracy for expressions like "foo.bar" or "list[0]".
    private fun findTokenAt(line: String, column: Int): Pair<String, Int>? {
        if (column >= line.length) return null

        var start = column
        var end = column

        // Expand to word boundaries
        while (start > 0 && line[start - 1].isLetterOrDigit()) start--
        while (end < line.length && line[end].isLetterOrDigit()) end++

        return if (start < end) Pair(line.substring(start, end), start) else null
    }

    private fun findClosestMappedLine(
        line: Int,
        sortedKeys: IntArray,
        mapping: Map<Int, Int>,
        targetLines: List<String>,
    ): Int {
        if (sortedKeys.isEmpty()) return line.coerceIn(0, (targetLines.size - 1).coerceAtLeast(0))

        val idx = sortedKeys.binarySearch(line)

        val closest = if (idx >= 0) {
            sortedKeys[idx]
        } else {
            val insertionPoint = -idx - 1
            when {
                insertionPoint == 0 -> sortedKeys[0]
                insertionPoint >= sortedKeys.size -> sortedKeys[sortedKeys.lastIndex]
                else -> {
                    val before = sortedKeys[insertionPoint - 1]
                    val after = sortedKeys[insertionPoint]
                    if (line - before <= after - line) before else after
                }
            }
        }

        return mapping[closest] ?: line
    }

    companion object {
        /**
         * Creates a TokenEditDistance from two text documents.
         */
        fun fromTexts(original: String, revised: String): TokenEditDistance {
            val originalLines = original.lines()
            val revisedLines = revised.lines()

            // Use LCS-based diff to find matching lines (strictly ascending pairs)
            val lcs = longestCommonSubsequence(originalLines, revisedLines)
            val lineMapping = HashMap<Int, Int>(lcs.size)
            val reverseLineMapping = HashMap<Int, Int>(lcs.size)
            val sortedOriginalKeys = IntArray(lcs.size)
            val sortedRevisedKeys = IntArray(lcs.size)

            lcs.forEachIndexed { index, (origIdx, revIdx) ->
                lineMapping[origIdx] = revIdx
                reverseLineMapping[revIdx] = origIdx
                sortedOriginalKeys[index] = origIdx
                sortedRevisedKeys[index] = revIdx
            }

            return TokenEditDistance(
                originalLines,
                revisedLines,
                lineMapping,
                reverseLineMapping,
                sortedOriginalKeys,
                sortedRevisedKeys,
            )
        }

        /**
         * Finds the longest common subsequence of lines between two documents.
         * Strips common prefix and suffix before running DP so localized edits in large
         * documents remain O(N) in both time and space.
         */
        private fun longestCommonSubsequence(original: List<String>, revised: List<String>): List<Pair<Int, Int>> {
            val m = original.size
            val n = revised.size

            var prefixLen = 0
            while (prefixLen < m && prefixLen < n && original[prefixLen] == revised[prefixLen]) {
                prefixLen++
            }

            var suffixLen = 0
            while (
                suffixLen < m - prefixLen &&
                suffixLen < n - prefixLen &&
                original[m - 1 - suffixLen] == revised[n - 1 - suffixLen]
            ) {
                suffixLen++
            }

            val result = ArrayList<Pair<Int, Int>>(prefixLen + suffixLen)
            for (i in 0 until prefixLen) {
                result.add(Pair(i, i))
            }

            val origMidLen = m - prefixLen - suffixLen
            val revMidLen = n - prefixLen - suffixLen
            if (origMidLen > 0 && revMidLen > 0) {
                result.addAll(middleLcs(original, revised, prefixLen, origMidLen, revMidLen))
            }

            val origSuffixStart = m - suffixLen
            val revSuffixStart = n - suffixLen
            for (k in 0 until suffixLen) {
                result.add(Pair(origSuffixStart + k, revSuffixStart + k))
            }

            return result
        }

        private fun middleLcs(
            original: List<String>,
            revised: List<String>,
            offset: Int,
            origMidLen: Int,
            revMidLen: Int,
        ): List<Pair<Int, Int>> {
            val dp = Array(origMidLen + 1) { IntArray(revMidLen + 1) }

            for (i in 1..origMidLen) {
                val origLine = original[offset + i - 1]
                for (j in 1..revMidLen) {
                    dp[i][j] = if (origLine == revised[offset + j - 1]) {
                        dp[i - 1][j - 1] + 1
                    } else {
                        maxOf(dp[i - 1][j], dp[i][j - 1])
                    }
                }
            }

            val middle = mutableListOf<Pair<Int, Int>>()
            var i = origMidLen
            var j = revMidLen
            while (i > 0 && j > 0) {
                when {
                    original[offset + i - 1] == revised[offset + j - 1] -> {
                        middle.add(Pair(offset + i - 1, offset + j - 1))
                        i--
                        j--
                    }
                    dp[i - 1][j] > dp[i][j - 1] -> i--
                    else -> j--
                }
            }
            middle.reverse()
            return middle
        }
    }
}

/**
 * Represents a position in a document using 0-based indexing.
 *
 * Note: This is intentionally separate from the existing 1-based Position classes
 * (groovyparser.Position and groovyparser.api.model.Position) because TokenEditDistance
 * works directly with List.lines() indices which are 0-based. Using 1-based Position
 * would require constant +1/-1 conversions, introducing potential off-by-one errors.
 *
 * @property line 0-based line index
 * @property column 0-based column index
 */
data class Position(val line: Int, val column: Int)
