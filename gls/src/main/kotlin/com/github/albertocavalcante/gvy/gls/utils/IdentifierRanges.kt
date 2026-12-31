// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.utils

import com.github.albertocavalcante.groovyparser.ast.SafePosition
import com.github.albertocavalcante.groovyparser.ast.staticMethodCallSourceNames
import com.github.albertocavalcante.gvy.gls.converters.toLspRange
import com.github.albertocavalcante.gvy.semantics.sourceSimpleName
import com.github.albertocavalcante.gvy.source.Utf16LineIndex
import com.github.albertocavalcante.gvy.source.Utf16Offset
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.util.concurrent.ConcurrentHashMap

/** The name this node declares or refers to as a symbol; null for nodes that have none. */
fun ASTNode.declaredName(): String? = when (this) {
    is VariableExpression -> name
    is Parameter -> name
    // A constructor's AST name is `<init>`; the source spells the class name.
    is MethodNode -> if (isConstructor) declaringClass?.sourceSimpleName() else name
    is FieldNode -> name
    is PropertyNode -> name
    is ClassNode -> sourceSimpleName()
    else -> null
}

/** Line-start table for one text, built once and reused for many offset/position lookups. */
class TextIndex(val text: String) {
    private val protocolIndex = Utf16LineIndex(text)
    private val groovyLineStarts = calculateGroovyLineStarts()
    private val groovyColumns = ConcurrentHashMap<Int, IntArray>()

    /** Offset of [p], clamped to the text. */
    fun offsetOf(p: Position): Int = protocolIndex.offsetOf(p.line, p.character)

    /** Position of [offset], found by binary search over the protocol line starts. */
    fun positionOf(offset: Int): Position {
        val line = protocolIndex.lineAt(offset)
        return Position(line, offset - protocolIndex.lineStart(line))
    }

    /** Groovy counts code points and advances lines on LF; LSP uses UTF-16 and also recognizes bare CR. */
    internal fun utf16Position(codePoints: Position): Position? {
        val column = groovyColumnOffsets(codePoints.line)?.getOrNull(codePoints.character) ?: return null
        val position = positionOf(groovyLineStarts[codePoints.line] + column)
        return position.takeIf { isValidPosition(it) }
    }

    internal fun utf16Range(codePoints: Range): Range? {
        val start = utf16Position(codePoints.start) ?: return null
        val end = utf16Position(codePoints.end) ?: return null
        return Range(start, end)
    }

    internal fun codePointPosition(utf16: Position): Position? {
        if (!isValidPosition(utf16)) return null
        val offset = offsetOf(utf16)
        val line = lineAt(offset, groovyLineStarts)
        val start = groovyLineStarts[line]
        val columns = groovyColumns[line]
        val column = if (columns == null) {
            // A single cursor lookup needs no full-line map allocation.
            text.codePointCount(start, offset)
        } else {
            val found = columns.binarySearch(offset - start)
            if (found >= 0) found else -found - 1
        }
        return Position(line, column)
    }

    internal fun isValidPosition(position: Position): Boolean =
        protocolIndex.isValidPosition(position.line, position.character)

    internal fun lineRange(line: Int): Range? =
        protocolIndex.lineLength(line)?.let { Range(Position(line, 0), Position(line, it)) }

    /** Absolute UTF-16 offset in Groovy's LF-only coordinate system, including line-break interiors. */
    internal fun groovyOffset(position: Position): Int? {
        val column = groovyColumnOffsets(position.line)?.getOrNull(position.character) ?: return null
        return groovyLineStarts[position.line] + column
    }

    internal fun compilerOffset(position: SafePosition): Utf16Offset? {
        val line = position.line.value
        val column = groovyColumnOffsets(line)?.getOrNull(position.column.value) ?: return null
        return Utf16Offset(groovyLineStarts[line] + column)
    }

    internal fun groovyLineStartOffset(line: Int): Int? = groovyLineStarts.getOrNull(line)

    private fun groovyColumnOffsets(line: Int): IntArray? {
        val start = groovyLineStarts.getOrNull(line) ?: return null
        return groovyColumns.computeIfAbsent(line) {
            val end = groovyLineStarts.getOrNull(line + 1)?.minus(1) ?: text.length
            val columns = IntArray(text.codePointCount(start, end) + 1)
            var at = start
            var column = 0
            while (at < end) {
                columns[column++] = at - start
                at += Character.charCount(text.codePointAt(at))
            }
            columns[column] = end - start
            columns
        }
    }

    private fun calculateGroovyLineStarts(): IntArray {
        val starts = arrayListOf(0)
        for (at in text.indices) {
            if (text[at] == '\n') starts += at + 1
        }
        return starts.toIntArray()
    }

    private fun lineAt(offset: Int, starts: IntArray): Int {
        var lo = 0
        var hi = starts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return lo
    }
}

/**
 * The first whole-word occurrence of [name] inside [range] of the indexed text, as an LSP range;
 * null if there is none. A name at the start of [range] may follow the `$` of a GString shorthand
 * (`"$name"`), and a name at the end of [range] may precede the `$` of an adjacent GString
 * interpolation (`"$name$other"`, `"$name${other}"`). Identifier characters are Java's, which
 * covers Groovy identifiers. A range that runs past the end of the text is clamped to it.
 * Occurrences inside string literals and comments are skipped, and so are annotations with their
 * argument lists, so a declaration range that starts at its annotations (`@Json("id") Long id`,
 * `@SuppressWarnings(value = 'x') def value()`, `@Canonical class Canonical`) resolves to the
 * declared name, not to the annotation's text. Each skip is a preference: if the name occurs only
 * in skipped text, the later passes still find it.
 */
fun firstNameOccurrence(index: TextIndex, range: Range, name: String): Range? {
    if (name.isEmpty()) return null
    // Slashy strings (/…/, $/…/$) are not recognised, so a quote inside one can hide the rest of the
    // line; fall back to a plain search rather than lose a declaration that is really there.
    return findName(index, range, name, NameScan(skipLiterals = true, skipAnnotations = true))
        ?: findName(index, range, name, NameScan(skipLiterals = true))
        ?: findName(index, range, name, NameScan(skipLiterals = false))
}

/** Static calls have only a whole-call AST span. Prove the source spelling at its start, never in arguments. */
internal fun ASTNode.staticMethodCallSelectorRange(index: TextIndex, allowAliases: Boolean = true): Range? {
    val span = toLspRange()?.let(index::utf16Range) ?: return null
    return staticMethodCallSourceNames(allowAliases).firstNotNullOfOrNull { name ->
        firstNameOccurrence(index, span, name)?.takeIf { it.start == span.start }
    }
}

/** Last whole identifier, ignoring comments and quoted strings without a plain-text fallback. */
internal fun lastNameOccurrence(index: TextIndex, range: Range, name: String): Range? =
    if (name.isEmpty()) null else findName(index, range, name, NameScan(skipLiterals = true, last = true))

/** What a name search ignores ([skipLiterals], [skipAnnotations]) and whether it keeps the [last] match. */
private class NameScan(val skipLiterals: Boolean, val last: Boolean = false, val skipAnnotations: Boolean = false)

private fun findName(index: TextIndex, range: Range, name: String, scan: NameScan): Range? {
    val skipLiterals = scan.skipLiterals
    val last = scan.last
    val skipAnnotations = scan.skipAnnotations
    val text = index.text
    val end = index.offsetOf(range.end)
    val start = index.offsetOf(range.start)
    var at = start
    var found: Range? = null
    while (at < end) {
        val skipTo = if (skipLiterals) skipLiteralOrComment(text, at) else at
        if (skipTo > at) {
            at = skipTo
        } else if (skipAnnotations && text[at] == '@' && text.getOrNull(at - 1) != '.') {
            // `.@` reads an attribute; any other `@` opens an annotation, whose name and arguments are not the
            // declaration's name even when spelled like it (`@Canonical class Canonical`).
            val nameEnd = annotationNameEnd(text, at + 1)
            at = if (text.getOrNull(nameEnd) == '(') skipParentheses(text, nameEnd) else nameEnd
        } else if (at + name.length <= end && isWholeWordAt(text, at, name, start, end)) {
            found = Range(index.positionOf(at), index.positionOf(at + name.length))
            if (!last) return found
            at += name.length
        } else {
            at++
        }
    }
    return found
}

/** The offset just past the qualified name at [from], where an argument list opens if one follows. */
private fun annotationNameEnd(text: String, from: Int): Int {
    var i = from
    while (i < text.length && (Character.isJavaIdentifierPart(text[i]) || text[i] == '.')) i++
    return i
}

/** The offset just past the parenthesis group that opens at [open], or the end of the text if unbalanced. */
private fun skipParentheses(text: String, open: Int): Int {
    var depth = 0
    var i = open
    while (i < text.length) {
        val skipTo = skipLiteralOrComment(text, i)
        if (skipTo > i) {
            i = skipTo
            continue
        }
        when (text[i]) {
            '(' -> depth++
            ')' -> depth--
        }
        i++
        if (depth == 0) return i
    }
    return text.length
}

/** If a string literal or comment starts at [at], the offset just past it; otherwise [at]. */
internal fun skipLiteralOrComment(text: String, at: Int): Int {
    val c = text[at]
    return when {
        c == '"' || c == '\'' -> skipString(text, at, c)
        c == '/' && text.startsWith("//", at) -> text.indexOf('\n', at).let { if (it < 0) text.length else it }
        c == '/' && text.startsWith("/*", at) -> text.indexOf("*/", at + 2).let { if (it < 0) text.length else it + 2 }
        else -> at
    }
}

private fun skipString(text: String, at: Int, quote: Char): Int {
    val triple = text.startsWith("$quote$quote$quote", at)
    val closer = if (triple) "$quote$quote$quote" else quote.toString()
    var i = at + closer.length
    while (i < text.length) {
        when {
            text[i] == '\\' -> i += 2
            text.startsWith(closer, i) -> return i + closer.length
            !triple && text[i] == '\n' -> return i
            else -> i++
        }
    }
    return text.length
}

/** Whether [name] occurs at [at] as a whole identifier, in a search over [[rangeStart], [rangeEnd]). */
private fun isWholeWordAt(text: String, at: Int, name: String, rangeStart: Int, rangeEnd: Int): Boolean =
    text.startsWith(name, at) &&
        startsWord(text, at, rangeStart) &&
        endsWord(text, at + name.length, rangeEnd)

/**
 * Whether a word can start at [at]. A `$` is an identifier character, so `x$name` does not contain the word
 * `name`. The one exception is a match at the very start of the searched range: callers search ranges that start
 * at an AST node, and the node of a GString shorthand interpolation (`"$name"`) covers the name without its
 * marker. An identifier that really contains the `$` belongs to a node that starts at or before it, and an escaped
 * `\$name` has no node of its own.
 */
private fun startsWord(text: String, at: Int, rangeStart: Int): Boolean =
    isWordBoundary(text, at - 1) || (at == rangeStart && text[at - 1] == '$')

/**
 * Whether a word can end at [after]. A `$` is an identifier character, so `name$x` does not contain the word
 * `name`. The one exception is a match at the very end of the searched range: callers search ranges that end at
 * an AST node, and a GString shorthand interpolation directly before another (`"$name$other"`, `"$name${other}"`)
 * ends right before the next `$`. An identifier that really contains the `$` belongs to a node that extends past it.
 */
private fun endsWord(text: String, after: Int, rangeEnd: Int): Boolean =
    isWordBoundary(text, after) || (after == rangeEnd && rangeEnd < text.length && text[rangeEnd] == '$')

private fun isWordBoundary(text: String, index: Int): Boolean {
    if (index !in text.indices) return true
    val start = if (index > 0 && Character.isLowSurrogate(text[index]) && Character.isHighSurrogate(text[index - 1])) {
        index - 1
    } else {
        index
    }
    return !Character.isJavaIdentifierPart(text.codePointAt(start))
}
