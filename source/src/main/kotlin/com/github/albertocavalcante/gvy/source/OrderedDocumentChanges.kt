// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.source

/** Raw zero-based line and UTF-16 code-unit coordinates; invalid values are reported at batch application. */
public data class RawUtf16Position(val line: Int, val character: Int)

/** A half-open range whose positions refer to the same document state. */
public data class RawUtf16Range(val start: RawUtf16Position, val endExclusive: RawUtf16Position)

/** One incoming change; each range addresses the result of the preceding change. */
public sealed interface DocumentChange {
    public data class Replace(val range: RawUtf16Range, val text: String) : DocumentChange
    public data class ReplaceAll(val text: String) : DocumentChange
}

/** Why a batch cannot be applied; reasons never retain source text. */
public enum class DocumentChangeRejectionReason {
    NEGATIVE_POSITION,
    LINE_OUT_OF_BOUNDS,
    REVERSED_RANGE,
    OUTPUT_TOO_LARGE,
}

/** Complete batch output, or rejection of one event without intermediate text. */
public sealed interface DocumentChangeResult {
    public data class Applied(val text: String) : DocumentChangeResult
    public data class Rejected(val changeIndex: Int, val reason: DocumentChangeRejectionReason) : DocumentChangeResult
}

/**
 * Applies changes in authored order against the evolving text, without mutating either input.
 *
 * Columns beyond a line's content clamp to that line's end. Negative positions, nonexistent lines
 * and authored reversed ranges reject the entire batch. Ranges are half-open and count raw UTF-16
 * units, including boundaries inside surrogate pairs. LF, CRLF and bare CR delimit lines.
 *
 * This is sequential incoming-change replay, not simultaneous edits against one original string.
 * Rejection never exposes intermediate text. Unrepresentable output lengths are rejected before
 * allocation; allocation failures propagate.
 */
public fun applyOrderedDocumentChanges(initialText: String, changes: List<DocumentChange>): DocumentChangeResult {
    if (changes.isEmpty()) return DocumentChangeResult.Applied(initialText)
    val document = MutableDocument(initialText)
    changes.forEachIndexed { index, change ->
        when (change) {
            is DocumentChange.ReplaceAll -> document.replaceAll(change.text)
            is DocumentChange.Replace -> document.applyReplace(change)?.let { reason ->
                return DocumentChangeResult.Rejected(index, reason)
            }
        }
    }
    return DocumentChangeResult.Applied(document.snapshot())
}

private const val INITIAL_LINE_CAPACITY = 64
private const val CRLF_BREAK_LENGTH = 2
private const val CAPACITY_GROWTH_FACTOR = 2L

/**
 * Mutable UTF-16 document buffer with an incremental line-start table.
 *
 * Whether offset `k >= 1` starts a line depends only on `(buffer[k - 1], buffer.getOrNull(k))`, so a
 * replacement over `[start, end)` only invalidates line starts inside `[maxOf(1, start), end]` and
 * shifts all later line starts by `replacement.length - (end - start)`.
 */
private class MutableDocument(initialText: String) {
    private val buffer = StringBuilder(initialText)
    private var lineStarts = IntArray(INITIAL_LINE_CAPACITY)
    private var lineCount = 0

    init {
        rebuildLineStarts()
    }

    fun replaceAll(text: String) {
        buffer.setLength(0)
        buffer.append(text)
        rebuildLineStarts()
    }

    fun applyReplace(change: DocumentChange.Replace): DocumentChangeRejectionReason? {
        val range = change.range
        val startLine = range.start.line
        val endLine = range.endExclusive.line
        val validationError = invalidRangeReason(range) ?: when {
            startLine >= lineCount || endLine >= lineCount -> DocumentChangeRejectionReason.LINE_OUT_OF_BOUNDS
            else -> null
        }
        if (validationError != null) return validationError

        val start = lineStarts[startLine] + minOf(range.start.character, lineLength(startLine))
        val end = lineStarts[endLine] + minOf(range.endExclusive.character, lineLength(endLine))
        if (checkedDocumentChangeLength(buffer.length, end - start, change.text.length) == null) {
            return DocumentChangeRejectionReason.OUTPUT_TOO_LARGE
        }

        updateBufferAndLines(start, end, change.text)
        return null
    }

    fun snapshot(): String = buffer.toString()

    private fun lineLength(line: Int): Int {
        val lineStart = lineStarts[line]
        if (line + 1 >= lineCount) return buffer.length - lineStart
        val nextStart = lineStarts[line + 1]
        val isCrlf = nextStart >= CRLF_BREAK_LENGTH &&
            buffer[nextStart - 1] == '\n' &&
            buffer[nextStart - CRLF_BREAK_LENGTH] == '\r'
        val breakLength = if (isCrlf) CRLF_BREAK_LENGTH else 1
        return nextStart - lineStart - breakLength
    }

    private fun rebuildLineStarts() {
        lineCount = 0
        appendLineStart(0)
        val length = buffer.length
        for (k in 1..length) {
            if (isLineStartAt(k)) appendLineStart(k)
        }
    }

    private fun updateBufferAndLines(start: Int, end: Int, replacement: String) {
        val delta = replacement.length - (end - start)
        val newEnd = start + replacement.length
        val oldRegionMin = maxOf(1, start)
        val firstOld = lowerBound(oldRegionMin)
        var lastOldExclusive = firstOld
        while (lastOldExclusive < lineCount && lineStarts[lastOldExclusive] <= end) {
            lastOldExclusive++
        }

        buffer.replace(start, end, replacement)

        val inserted = collectLineStartsInRange(oldRegionMin, newEnd)
        val countDiff = inserted.size - (lastOldExclusive - firstOld)
        val newLineCount = lineCount + countDiff
        ensureCapacity(newLineCount)
        shiftTailLineStarts(firstOld + inserted.size, lastOldExclusive, countDiff, delta, newLineCount)
        for (i in inserted.indices) {
            lineStarts[firstOld + i] = inserted[i]
        }
        lineCount = newLineCount
    }

    private fun shiftTailLineStarts(
        tailDest: Int,
        lastOldExclusive: Int,
        countDiff: Int,
        delta: Int,
        newLineCount: Int,
    ) {
        if (lineCount <= lastOldExclusive) return
        if (countDiff != 0) {
            lineStarts.copyInto(
                destination = lineStarts,
                destinationOffset = tailDest,
                startIndex = lastOldExclusive,
                endIndex = lineCount,
            )
        }
        if (delta != 0) {
            for (i in tailDest until newLineCount) {
                lineStarts[i] += delta
            }
        }
    }

    private fun collectLineStartsInRange(fromInclusive: Int, toInclusive: Int): IntArray {
        var count = 0
        for (k in fromInclusive..toInclusive) {
            if (isLineStartAt(k)) count++
        }
        if (count == 0) return IntArray(0)
        val result = IntArray(count)
        var idx = 0
        for (k in fromInclusive..toInclusive) {
            if (isLineStartAt(k)) result[idx++] = k
        }
        return result
    }

    private fun isLineStartAt(k: Int): Boolean {
        val prev = buffer[k - 1]
        return prev == '\n' || (prev == '\r' && (k == buffer.length || buffer[k] != '\n'))
    }

    private fun lowerBound(target: Int): Int {
        var low = 1
        var high = lineCount
        while (low < high) {
            val mid = (low + high) ushr 1
            if (lineStarts[mid] < target) low = mid + 1 else high = mid
        }
        return low
    }

    private fun appendLineStart(offset: Int) {
        ensureCapacity(lineCount + 1)
        lineStarts[lineCount++] = offset
    }

    private fun ensureCapacity(required: Int) {
        if (required <= lineStarts.size) return
        val doubled = minOf(lineStarts.size.toLong() * CAPACITY_GROWTH_FACTOR, Int.MAX_VALUE.toLong()).toInt()
        lineStarts = lineStarts.copyOf(maxOf(required, doubled))
    }
}

private fun invalidRangeReason(range: RawUtf16Range): DocumentChangeRejectionReason? = when {
    range.start.line < 0 || range.start.character < 0 ||
        range.endExclusive.line < 0 || range.endExclusive.character < 0 ->
        DocumentChangeRejectionReason.NEGATIVE_POSITION
    range.start.line > range.endExclusive.line ||
        (range.start.line == range.endExclusive.line && range.start.character > range.endExclusive.character) ->
        DocumentChangeRejectionReason.REVERSED_RANGE
    else -> null
}

/** Calculates a replacement length from validated nonnegative lengths without allocating the result. */
internal fun checkedDocumentChangeLength(currentLength: Int, removedLength: Int, replacementLength: Int): Int? =
    (currentLength.toLong() - removedLength + replacementLength).takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
