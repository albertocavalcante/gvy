// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.converters.toGroovyPosition
import com.github.albertocavalcante.gvy.gls.utils.DeclarationRanges
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.declaredName
import com.github.albertocavalcante.gvy.gls.utils.firstNameOccurrence
import com.github.albertocavalcante.gvy.gls.utils.lastNameOccurrence
import com.github.albertocavalcante.gvy.gls.utils.skipLiteralOrComment
import com.github.albertocavalcante.gvy.semantics.sourceSimpleName
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.PropertyNode
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.net.URI

/**
 * Whether a caret at [position] can mean the declaration [this]. A declaration's range covers its whole body, so
 * the node found at a blank, a keyword, a comment or a call the file does not declare is the declaration itself;
 * only a caret on its name means it. Where the name cannot be located in the source, the identifier under the
 * caret decides. Nodes of other kinds are not judged here and qualify.
 */
internal fun ASTNode.isNamedAt(position: Position, source: TextIndex): Boolean {
    val ranges = DeclarationRanges(source)
    fun written(name: String?): Range? =
        name?.let { ranges.range(this)?.let { all -> firstNameOccurrence(source, all, it) } }
    val word by lazy { source.identifierAt(position) }
    return when (this) {
        is MethodNode -> {
            val name = if (isConstructor) declaringClass?.sourceSimpleName() else name
            val nameRange = if (isConstructor) written(name) else ranges.methodName(this)
            nameRange?.holds(position) ?: (word == name)
        }
        is FieldNode, is PropertyNode -> memberName(ranges, source)?.holds(position) ?: (word == declaredName())
        // A type use has a node of its own that covers just the use; an alias does not spell the class name.
        // The class of a script has no name in its source, and its range is the whole file.
        is ClassNode -> written(sourceSimpleName())?.holds(position) ?: (word.isNotEmpty() && !isScript)
        else -> true
    }
}

/**
 * Where a field or property is named: the last time its name stands before its initial value, so that a type or an
 * annotation spelled like it (`foo.Bar foo`) is not taken for the name.
 */
internal fun ASTNode.memberName(ranges: DeclarationRanges, source: TextIndex): Range? {
    val whole = ranges.range(this) ?: return null
    val initialValue = when (this) {
        is FieldNode -> initialExpression
        is PropertyNode -> field?.initialExpression
        else -> null
    }
    // An initial value without a position leaves no way to tell the name from a use of it there.
    val end = if (initialValue == null) whole.end else ranges.range(initialValue)?.start ?: return null
    return declaredName()?.let { lastNameOccurrence(source, Range(whole.start, end), it) }
}

/**
 * Whether the node at [position] is a declaration that the caret is inside of but does not name. With
 * [typeUsesQualify], a class is judged only when this document declares it: any segment of a type written in a
 * header (`extends p.Base`, `Outer.Inner`) then still means that type.
 */
internal fun CompiledDocumentSnapshot.isOffDeclarationName(
    documentUri: URI,
    position: Position,
    typeUsesQualify: Boolean = false,
): Boolean {
    val source = TextIndex(sourceText)
    val node = source.codePointPosition(position)?.toGroovyPosition()
        ?.let { parseResult.astModel.getNodeAt(documentUri, it) }
    val isTypeUse = node is ClassNode && parseResult.ast?.classes.orEmpty().none { it === node }
    return node != null && !(typeUsesQualify && isTypeUse) && !node.isNamedAt(position, source)
}

/**
 * Whether a caret at [position] can mean the definition named [name] that occupies [definition] (in code points, as
 * the index stores it): the caret is on a whole-word occurrence of the name there, outside comments and strings.
 * A name that stands nowhere in code (a quoted method name) is looked for in strings and comments instead. A
 * definition whose name is unknown is not judged.
 */
internal fun TextIndex.namesDefinitionAt(position: Position, definition: Range, name: String?): Boolean {
    if (name.isNullOrEmpty()) return true
    val within = utf16Range(definition) ?: return false
    val from = offsetOf(within.start)
    val to = offsetOf(within.end)
    val caret = offsetOf(position)
    val written = wholeWords(name, from, to, skipLiterals = true).ifEmpty { wholeWords(name, from, to, false) }
    return written.any { it <= caret && caret <= it + name.length }
}

/** The offsets in `[from, to)` where [name] stands as a whole identifier. */
private fun TextIndex.wholeWords(name: String, from: Int, to: Int, skipLiterals: Boolean): List<Int> {
    val found = mutableListOf<Int>()
    var at = from
    while (at < to) {
        val afterLiteral = if (skipLiterals) skipLiteralOrComment(text, at) else at
        when {
            afterLiteral > at -> at = afterLiteral
            at + name.length <= to && text.startsWith(name, at) && text.isWholeWord(at, name.length) -> {
                found += at
                at += name.length
            }
            else -> at++
        }
    }
    return found
}

private fun String.isWholeWord(at: Int, length: Int): Boolean =
    !joinsIdentifier(at - 1) && !joinsIdentifier(at + length)

private fun String.joinsIdentifier(index: Int): Boolean =
    index in indices && Character.isJavaIdentifierPart(this[index])

/** Inclusive at both ends: a caret directly after the name still means it. */
private fun Range.holds(position: Position): Boolean = !position.isBefore(start) && !end.isBefore(position)

private fun Position.isBefore(other: Position): Boolean =
    line < other.line || (line == other.line && character < other.character)

/** The identifier that contains [position] or ends at it; empty when there is none. */
private fun TextIndex.identifierAt(position: Position): String {
    val at = offsetOf(position)
    var start = at
    while (start > 0 &&
        isIdentifierPart(text.codePointBefore(start))
    ) {
        start -= Character.charCount(text.codePointBefore(start))
    }
    var end = at
    while (end < text.length &&
        isIdentifierPart(text.codePointAt(end))
    ) {
        end += Character.charCount(text.codePointAt(end))
    }
    return text.substring(start, end)
}

private fun isIdentifierPart(codePoint: Int): Boolean =
    Character.isJavaIdentifierPart(codePoint) && !Character.isIdentifierIgnorable(codePoint)
